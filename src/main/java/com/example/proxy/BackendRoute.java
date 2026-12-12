package com.example.proxy;

import java.io.IOException;
import java.net.URI;
import java.time.Duration;

import org.apache.camel.Exchange;
import org.apache.camel.builder.RouteBuilder;
import org.apache.camel.component.http.HttpComponent;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;

import jakarta.enterprise.context.ApplicationScoped;

@ApplicationScoped
public class BackendRoute extends RouteBuilder {
    private static final Logger log = Logger.getLogger(BackendRoute.class);

    @ConfigProperty(name = "backend.url")
    URI backend;

    @ConfigProperty(name = "backend.request-timeout")
    Duration requestTimeout;

    @Override
    public void configure() {
        HttpComponent http = getContext().getComponent(backend.getScheme(), HttpComponent.class);
        http.setAutomaticRetriesDisabled(true);
        http.setCookieManagementDisabled(true);
        http.setContentCompressionDisabled(true);

        onException(IOException.class)
                .onWhen(header(Exchange.HTTP_METHOD).isEqualTo("GET"))
                .maximumRedeliveries(1)
                .onRedelivery(exchange -> log.infof("Retrying backend request to %s",
                        exchange.getMessage().getHeader(Exchange.HTTP_URI)))
                .handled(true)
                .process(exchange -> {
                    exchange.getMessage().removeHeaders("*");
                    exchange.getMessage().setHeader(Exchange.HTTP_RESPONSE_CODE, 502);
                    exchange.getMessage().setBody("Bad Gateway");
                });

        from("direct:backend")
                .routeId("backend")
                .to(backend.toASCIIString()
                        + "?throwExceptionOnFailure=false&copyHeaders=false"
                        + "&responseTimeout=" + requestTimeout.toMillis());
    }
}
