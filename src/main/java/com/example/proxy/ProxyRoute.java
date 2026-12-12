package com.example.proxy;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;

import org.eclipse.microprofile.config.inject.ConfigProperty;

import io.vertx.core.MultiMap;
import io.vertx.core.buffer.Buffer;
import io.vertx.ext.web.Router;
import io.vertx.ext.web.RoutingContext;
import io.vertx.ext.web.handler.BodyHandler;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;

@ApplicationScoped
public class ProxyRoute {
    private static final Set<String> HOP_BY_HOP = Set.of(
            "connection", "keep-alive", "proxy-connection", "proxy-authenticate",
            "proxy-authorization", "te", "trailer", "transfer-encoding", "upgrade");

    private final HttpClient client = HttpClient.newHttpClient();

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
        URI target = URI.create(base + context.request().uri());
        Buffer body = context.body() == null ? null : context.body().buffer();
        HttpRequest.BodyPublisher publisher = body == null
                ? HttpRequest.BodyPublishers.noBody()
                : HttpRequest.BodyPublishers.ofByteArray(body.getBytes());
        HttpRequest.Builder outgoing = HttpRequest.newBuilder(target)
                .timeout(Duration.ofSeconds(30))
                .method(context.request().method().name(), publisher);

        Set<String> excluded = excludedHeaders(context.request().headers());
        excluded.addAll(Set.of("host", "content-length", "expect"));
        context.request().headers().forEach(header -> {
            if (!excluded.contains(header.getKey().toLowerCase(Locale.ROOT))) {
                outgoing.header(header.getKey(), header.getValue());
            }
        });

        client.sendAsync(outgoing.build(), HttpResponse.BodyHandlers.ofByteArray())
                .whenComplete((upstream, error) -> context.vertx().runOnContext(ignored -> {
                    if (context.response().ended()) {
                        return;
                    }
                    if (error != null) {
                        context.response().setStatusCode(502).end("Bad Gateway");
                        return;
                    }
                    MultiMap headers = context.response().headers();
                    Set<String> responseExcluded = excludedHeaders(upstream.headers().map());
                    responseExcluded.add("content-length");
                    upstream.headers().map().forEach((name, values) -> {
                        if (!responseExcluded.contains(name.toLowerCase(Locale.ROOT))) {
                            values.forEach(value -> headers.add(name, value));
                        }
                    });
                    context.response().setStatusCode(upstream.statusCode()).end(Buffer.buffer(upstream.body()));
                }));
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

    private static Set<String> excludedHeaders(java.util.Map<String, java.util.List<String>> headers) {
        Set<String> excluded = new HashSet<>(HOP_BY_HOP);
        for (String value : headers.getOrDefault("connection", java.util.List.of())) {
            for (String name : value.split(",")) {
                excluded.add(name.trim().toLowerCase(Locale.ROOT));
            }
        }
        return excluded;
    }
}
