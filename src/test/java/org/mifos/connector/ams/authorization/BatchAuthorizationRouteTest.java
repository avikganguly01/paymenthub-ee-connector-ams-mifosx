package org.mifos.connector.ams.authorization;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import java.math.BigDecimal;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import org.apache.camel.builder.AdviceWith;
import org.apache.camel.builder.RouteBuilder;
import org.apache.camel.impl.DefaultCamelContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.web.client.RestTemplateBuilder;
import org.springframework.test.util.ReflectionTestUtils;

/**
 * PHEE-493, through the Camel routes: when the payer's account can't be looked up, or isn't found, the caller still
 * gets an N on its callback URL, so its batch doesn't wait for an answer that never comes.
 */
class BatchAuthorizationRouteTest {

    private final CompletableFuture<String> received = new CompletableFuture<>();
    private HttpServer server;
    private DefaultCamelContext camel;

    @BeforeEach
    void callbackReceiver() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/callback", exchange -> {
            received.complete(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            exchange.sendResponseHeaders(200, -1);
            exchange.close();
        });
        server.start();
    }

    @AfterEach
    void stop() {
        if (camel != null) {
            camel.stop();
        }
        server.stop(0);
    }

    /** The routes, with the REST entry replaced and the account lookup stubbed by {@code lookup}. */
    private void start(RouteBuilder lookup) throws Exception {
        BatchAuthorizationRouteBuilder routes = new BatchAuthorizationRouteBuilder(new RestTemplateBuilder());
        ReflectionTestUtils.setField(routes, "objectMapper", new ObjectMapper());
        ReflectionTestUtils.setField(routes, "defaultPayerIdentifierType", "MSISDN");
        camel = new DefaultCamelContext();
        camel.addRoutes(routes);
        camel.addRoutes(lookup);
        AdviceWith.adviceWith(camel, "batch-authorization", a -> a.replaceFromWith("direct:batch-authorization-request"));
        camel.start();
    }

    private JsonNode check() throws Exception {
        String callbackUrl = "http://127.0.0.1:" + server.getAddress().getPort() + "/callback";
        camel.createProducerTemplate().send("direct:batch-authorization-check", e -> {
            e.setProperty(BatchAuthorizationRouteBuilder.CORRELATION_ID, "4711");
            e.setProperty(BatchAuthorizationRouteBuilder.CALLBACK_URL, callbackUrl);
            e.setProperty(BatchAuthorizationRouteBuilder.BATCH_ID, "b-1");
            e.setProperty(BatchAuthorizationRouteBuilder.CURRENCY, "USD");
            e.setProperty(BatchAuthorizationRouteBuilder.AMOUNT, new BigDecimal("250.75"));
        });
        return new ObjectMapper().readTree(received.get(5, TimeUnit.SECONDS));
    }

    @Test
    void aFailedLookupIsAnsweredN() throws Exception {
        start(new RouteBuilder() {

            @Override
            public void configure() {
                from("direct:get-external-account").throwException(new IllegalStateException("Fineract is down"));
            }
        });

        JsonNode answer = check();

        assertThat(answer.get("clientCorrelationId").asText()).isEqualTo("4711");
        assertThat(answer.get("status").asText()).isEqualTo("N");
        assertThat(answer.get("reason").asText()).isEqualTo("The payer's bank couldn't check the payer's account");
    }

    @Test
    void aPayerWithNoAccountIsAnsweredN() throws Exception {
        start(new RouteBuilder() {

            @Override
            public void configure() {
                // the lookup finds nothing: no external account ID is set
                from("direct:get-external-account").log("no account");
            }
        });

        JsonNode answer = check();

        assertThat(answer.get("status").asText()).isEqualTo("N");
        assertThat(answer.get("reason").asText()).isEqualTo("The payer has no account at this bank");
    }
}
