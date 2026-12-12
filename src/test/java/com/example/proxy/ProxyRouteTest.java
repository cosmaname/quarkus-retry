package com.example.proxy;

import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Map;

import com.sun.net.httpserver.HttpServer;
import io.quarkus.test.common.QuarkusTestResource;
import io.quarkus.test.common.QuarkusTestResourceLifecycleManager;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;

@QuarkusTest
@QuarkusTestResource(ProxyRouteTest.Backend.class)
class ProxyRouteTest {
    @Test
    void forwardsMethodPathQueryAndHeaders() {
        String result = given()
                .header("X-Request-Id", "request-123")
                .when().get("/items/one?sort=desc&limit=2")
                .then().statusCode(200)
                .header("X-Backend", "yes")
                .extract().asString();

        assertEquals("GET /items/one?sort=desc&limit=2 request-123", result);
    }

    @Test
    void forwardsBinaryBodyAndBackendErrorResponse() {
        byte[] payload = {0, 1, 2, (byte) 255};
        byte[] result = given()
                .contentType("application/octet-stream")
                .body(payload)
                .when().post("/error")
                .then().statusCode(422)
                .contentType("application/octet-stream")
                .extract().asByteArray();

        assertArrayEquals(payload, result);
    }

    @Test
    void returnsBadGatewayWhenBackendDisconnects() {
        given().when().get("/disconnect")
                .then().statusCode(502);
    }

    public static class Backend implements QuarkusTestResourceLifecycleManager {
        private HttpServer server;

        @Override
        public Map<String, String> start() {
            try {
                server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
                server.createContext("/", exchange -> {
                    if (exchange.getRequestURI().getPath().equals("/disconnect")) {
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
                    exchange.sendResponseHeaders(status, response.length);
                    try (var output = exchange.getResponseBody()) {
                        output.write(response);
                    }
                });
                server.start();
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
