package com.example.proxy;

import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import com.sun.net.httpserver.HttpServer;
import io.quarkus.test.common.QuarkusTestResource;
import io.quarkus.test.common.QuarkusTestResourceLifecycleManager;
import io.quarkus.test.junit.QuarkusTest;
import org.eclipse.microprofile.config.ConfigProvider;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.junit.jupiter.api.Test;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

@QuarkusTest
@QuarkusTestResource(ProxyRouteTest.Backend.class)
class ProxyRouteTest {
    private static final int CALL_COUNT = 3;
    private static final Logger log = LoggerFactory.getLogger(ProxyRouteTest.class);
    private static final AtomicInteger disconnectGetAttempts = new AtomicInteger();
    private static final AtomicInteger disconnectPostAttempts = new AtomicInteger();

    @ConfigProperty(name = "backend.url")
    URI backend;

    @Test
    void forwardsMethodPathQueryAndHeaders() {
        for (int call = 1; call <= CALL_COUNT; call++) {
            log.info("call {}/{}: connecting to {} with GET /items/one?sort=desc&limit=2 payload=<empty>",
                    call, CALL_COUNT, backend);
            var response = given()
                    .header("X-Request-Id", "request-123")
                    .when().get("/items/one?sort=desc&limit=2")
                    .then().statusCode(200)
                    .header("X-Backend", "yes")
                    .extract().response();

            String result = response.asString();
            log.info("call {}/{}: received response from {} status=200 payload={}", call, CALL_COUNT, backend, result);
            assertEquals("GET /items/one?sort=desc&limit=2 request-123", result);
            assertEquals(List.of("first=1", "second=2"), response.getHeaders().getValues("Set-Cookie"));
        }
    }

    @Test
    void forwardsBinaryBodyAndBackendErrorResponse() {
        byte[] payload = {0, 1, 2, (byte) 255};
        for (int call = 1; call <= CALL_COUNT; call++) {
            log.info("call {}/{}: connecting to {} with POST /error payload(hex)={}",
                    call, CALL_COUNT, backend, HexFormat.of().formatHex(payload));
            byte[] result = given()
                    .contentType("application/octet-stream")
                    .body(payload)
                    .when().post("/error")
                    .then().statusCode(422)
                    .contentType("application/octet-stream")
                    .extract().asByteArray();

            log.info("call {}/{}: received response from {} status=422 payload(hex)={}",
                    call, CALL_COUNT, backend, HexFormat.of().formatHex(result));
            assertArrayEquals(payload, result);
        }
    }

    @Test
    void returnsBadGatewayWhenBackendDisconnects() {
        disconnectGetAttempts.set(0);
        for (int call = 1; call <= CALL_COUNT; call++) {
            log.info("call {}/{}: connecting to {} with GET /disconnect payload=<empty>", call, CALL_COUNT, backend);
            String result = given().when().get("/disconnect")
                    .then().statusCode(502).extract().asString();
            log.info("call {}/{}: received response from proxy status=502 payload={}", call, CALL_COUNT, result);
            assertEquals(call * 2, disconnectGetAttempts.get());
        }
    }

    @Test
    void doesNotRetryPostWhenBackendDisconnects() {
        disconnectPostAttempts.set(0);
        for (int call = 1; call <= CALL_COUNT; call++) {
            given().body("payload").when().post("/disconnect")
                    .then().statusCode(502);
            assertEquals(call, disconnectPostAttempts.get());
        }
    }

    public static class Backend implements QuarkusTestResourceLifecycleManager {
        private HttpServer server;
        private final AtomicBoolean delayFirstRequest = new AtomicBoolean();

        @Override
        public Map<String, String> start() {
            try {
                String delayOverride = System.getProperty("test.backend.delay");
                delayFirstRequest.set(delayOverride == null
                        ? ThreadLocalRandom.current().nextBoolean()
                        : Boolean.parseBoolean(delayOverride));
                server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
                server.createContext("/", exchange -> {
                    if (exchange.getRequestURI().getPath().equals("/disconnect")) {
                        if (exchange.getRequestMethod().equals("GET")) {
                            disconnectGetAttempts.incrementAndGet();
                        } else if (exchange.getRequestMethod().equals("POST")) {
                            disconnectPostAttempts.incrementAndGet();
                        }
                        exchange.close();
                        return;
                    }
                    byte[] response;
                    int status;
                    if (exchange.getRequestURI().getPath().equals("/error")) {
                        response = exchange.getRequestBody().readAllBytes();
                        exchange.getResponseHeaders().add("Content-Type", "application/octet-stream");
                        status = 422;
                    } else {
                        String request = exchange.getRequestMethod() + " " + exchange.getRequestURI()
                                + " " + exchange.getRequestHeaders().getFirst("X-Request-Id");
                        response = request.getBytes(StandardCharsets.UTF_8);
                        status = 200;
                    }
                    exchange.getResponseHeaders().add("X-Backend", "yes");
                    exchange.getResponseHeaders().add("Set-Cookie", "first=1");
                    exchange.getResponseHeaders().add("Set-Cookie", "second=2");
                    if (delayFirstRequest.getAndSet(false)) {
                        Duration timeout = ConfigProvider.getConfig().getValue("backend.request-timeout", Duration.class);
                        Duration delay = timeout.plusSeconds(1);
                        log.info("test backend delaying response for {} by {} (configured timeout {})",
                                exchange.getRequestURI(), delay, timeout);
                        try {
                            Thread.sleep(delay.toMillis());
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                            exchange.close();
                            return;
                        }
                    }
                    exchange.sendResponseHeaders(status, response.length);
                    try (var output = exchange.getResponseBody()) {
                        output.write(response);
                    }
                });
                server.start();
                log.info("test backend will delay first eligible response: {}", delayFirstRequest.get());
                return Map.of("backend.url", "http://127.0.0.1:" + server.getAddress().getPort());
            } catch (IOException e) {
                throw new IllegalStateException("Could not start test backend", e);
            }
        }

        @Override
        public void stop() {
            server.stop(0);
        }
    }
}
