package com.example.proxy;

import java.net.URI;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

import org.apache.camel.Exchange;
import org.apache.camel.ProducerTemplate;
import org.eclipse.microprofile.config.inject.ConfigProperty;

import io.vertx.core.MultiMap;
import io.vertx.core.buffer.Buffer;
import io.vertx.ext.web.Router;
import io.vertx.ext.web.RoutingContext;
import io.vertx.ext.web.handler.BodyHandler;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.inject.Inject;

@ApplicationScoped
public class ProxyRoute {
    private static final Set<String> HOP_BY_HOP = Set.of(
            "connection", "keep-alive", "proxy-connection", "proxy-authenticate",
            "proxy-authorization", "te", "trailer", "transfer-encoding", "upgrade");

    @Inject
    ProducerTemplate producer;

    @ConfigProperty(name = "backend.url")
    URI backend;

    void register(@Observes Router router) {
        if (!Set.of("http", "https").contains(backend.getScheme())
                || backend.getHost() == null || backend.getRawQuery() != null || backend.getRawFragment() != null) {
            throw new IllegalArgumentException("backend.url must be an HTTP(S) URL without a query or fragment");
        }
        router.route().handler(BodyHandler.create());
        router.route().handler(this::forward);
    }

    private void forward(RoutingContext context) {
        String base = backend.toASCIIString().replaceAll("/+$", "");
        String requestUri = context.request().uri();
        int queryStart = requestUri.indexOf('?');
        String target = base + (queryStart < 0 ? requestUri : requestUri.substring(0, queryStart));
        Buffer body = context.body() == null ? null : context.body().buffer();
        byte[] payload = body == null ? null : body.getBytes();

        Set<String> excluded = excludedHeaders(context.request().headers());
        excluded.addAll(Set.of("host", "content-length", "expect"));
        Map<String, Object> requestHeaders = new HashMap<>();
        for (String name : context.request().headers().names()) {
            String lowerName = name.toLowerCase(Locale.ROOT);
            if (!excluded.contains(lowerName) && !lowerName.startsWith("camelhttp")
                    && !lowerName.startsWith("camelresthttp")) {
                var values = context.request().headers().getAll(name);
                requestHeaders.put(name, values.size() == 1 ? values.get(0) : values);
            }
        }
        requestHeaders.put(Exchange.HTTP_URI, target);
        requestHeaders.put(Exchange.HTTP_METHOD, context.request().method().name());
        if (queryStart >= 0) {
            requestHeaders.put(Exchange.HTTP_RAW_QUERY, requestUri.substring(queryStart + 1));
        }

        context.vertx().executeBlocking(() -> {
                    Exchange exchange = producer.send("direct:backend", request -> {
                        request.getMessage().setHeaders(requestHeaders);
                        request.getMessage().setBody(payload);
                    });
                    if (exchange.getException() == null) {
                        exchange.getMessage().setBody(exchange.getMessage().getBody(byte[].class));
                    }
                    return exchange;
                }, false)
                .onComplete(result -> {
                    if (context.response().ended()) {
                        return;
                    }
                    if (result.failed() || result.result().getException() != null) {
                        context.response().setStatusCode(502).end("Bad Gateway");
                        return;
                    }
                    var upstream = result.result().getMessage();
                    MultiMap headers = context.response().headers();
                    Set<String> responseExcluded = new HashSet<>(HOP_BY_HOP);
                    responseExcluded.add("content-length");
                    Object connection = upstream.getHeader("Connection");
                    if (connection != null) {
                        for (String name : connection.toString().split(",")) {
                            responseExcluded.add(name.trim().toLowerCase(Locale.ROOT));
                        }
                    }
                    upstream.getHeaders().forEach((name, value) -> {
                        String lowerName = name.toLowerCase(Locale.ROOT);
                        if (!responseExcluded.contains(lowerName) && !lowerName.startsWith("camelhttp")
                                && !lowerName.startsWith("camelresthttp")) {
                            if (value instanceof Iterable<?> values) {
                                values.forEach(item -> headers.add(name, item.toString()));
                            } else if (value != null) {
                                headers.add(name, value.toString());
                            }
                        }
                    });
                    Integer status = upstream.getHeader(Exchange.HTTP_RESPONSE_CODE, Integer.class);
                    byte[] response = upstream.getBody(byte[].class);
                    context.response().setStatusCode(status == null ? 502 : status)
                            .end(Buffer.buffer(response == null ? new byte[0] : response));
                });
    }

    private static Set<String> excludedHeaders(MultiMap headers) {
        Set<String> excluded = new HashSet<>(HOP_BY_HOP);
        for (String value : headers.getAll("Connection")) {
            for (String name : value.split(",")) {
                excluded.add(name.trim().toLowerCase(Locale.ROOT));
            }
        }
        return excluded;
    }
}
