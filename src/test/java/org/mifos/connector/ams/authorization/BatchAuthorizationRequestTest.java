package org.mifos.connector.ams.authorization;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.math.BigDecimal;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import org.apache.camel.Exchange;
import org.apache.camel.impl.DefaultCamelContext;
import org.apache.camel.support.DefaultExchange;
import org.junit.jupiter.api.Test;
import org.springframework.boot.web.client.RestTemplateBuilder;
import org.springframework.test.util.ReflectionTestUtils;

/** PHEE-493: the request is checked before the 202, and the answer goes to the caller's callback URL. */
class BatchAuthorizationRequestTest {

    private static final String BODY = "{\"batchID\":\"b-1\",\"payerIdentifier\":\"0413509790\",\"currency\":\"USD\",\"amount\":\"250.75\"}";

    private static BatchAuthorizationRouteBuilder routes() {
        BatchAuthorizationRouteBuilder routes = new BatchAuthorizationRouteBuilder(new RestTemplateBuilder());
        ReflectionTestUtils.setField(routes, "objectMapper", new ObjectMapper());
        ReflectionTestUtils.setField(routes, "defaultPayerIdentifierType", "MSISDN");
        return routes;
    }

    private static Exchange request(String command, String correlationId, String tenant, String body) {
        Exchange e = new DefaultExchange(new DefaultCamelContext());
        e.getIn().setHeader("batchId", "b-1");
        e.getIn().setHeader("command", command);
        e.getIn().setHeader("X-Client-Correlation-ID", correlationId);
        e.getIn().setHeader("X-Callback-URL", "http://payer.example/callback");
        e.getIn().setHeader("Platform-TenantId", tenant);
        e.getIn().setBody(body);
        return e;
    }

    @Test
    void aCompleteRequestIsAccepted_andThePayerIsLookedUpInItsTenant() throws Exception {
        Exchange e = request("authorize", "4711", "greenbank", BODY);
        routes().accept(e);

        assertThat(e.getIn().getHeader(Exchange.HTTP_RESPONSE_CODE)).isEqualTo(202);
        assertThat(e.getProperty("tenantId")).isEqualTo("greenbank");
        assertThat(e.getProperty("partyIdType")).isEqualTo("MSISDN");
        assertThat(e.getProperty("partyId")).isEqualTo("0413509790");
        assertThat(e.getProperty(BatchAuthorizationRouteBuilder.AMOUNT)).isEqualTo(new BigDecimal("250.75"));
        assertThat(e.getProperty(BatchAuthorizationRouteBuilder.CALLBACK_URL)).isEqualTo("http://payer.example/callback");
        assertThat(e.getIn().getHeaders()).doesNotContainKey("X-Client-Correlation-ID");
    }

    @Test
    void theCallersIdentifierTypeWins() throws Exception {
        Exchange e = request("authorize", "4711", "greenbank", BODY.replace("}", ",\"payerIdentifierType\":\"ACCOUNT_ID\"}"));
        routes().accept(e);
        assertThat(e.getProperty("partyIdType")).isEqualTo("ACCOUNT_ID");
    }

    @Test
    void anIncompleteRequestIs400_andNothingIsChecked() throws Exception {
        for (Exchange e : new Exchange[] { request("approve", "4711", "greenbank", BODY), request("authorize", null, "greenbank", BODY),
                request("authorize", "4711", null, BODY), request("authorize", "4711", "greenbank", BODY.replace("250.75", "-1")),
                request("authorize", "4711", "greenbank", "{}"),
                request("authorize", "4711", "greenbank", "<AuthorizationRequest><amount>1</amount></AuthorizationRequest>") }) {
            routes().accept(e);
            assertThat(e.getIn().getHeader(Exchange.HTTP_RESPONSE_CODE)).isEqualTo(400);
            assertThat(e.getProperty(BatchAuthorizationRouteBuilder.CORRELATION_ID)).isNull();
        }
    }

    @Test
    void theAnswerIsPostedAsJsonToTheCallbackUrl() throws IOException, Exception {
        CompletableFuture<String> received = new CompletableFuture<>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/callback", exchange -> {
            received.complete(exchange.getRequestHeaders().getFirst("Content-Type") + " "
                    + new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            exchange.sendResponseHeaders(200, -1);
            exchange.close();
        });
        server.start();
        try {
            Exchange e = new DefaultExchange(new DefaultCamelContext());
            e.setProperty(BatchAuthorizationRouteBuilder.CALLBACK_URL, "http://127.0.0.1:" + server.getAddress().getPort() + "/callback");
            routes().send(e, new BatchFundsCheck.Answer("4711", "N", "Insufficient funds in the payer's account"));

            String got = received.get(5, TimeUnit.SECONDS);
            assertThat(got).startsWith("application/json");
            assertThat(new ObjectMapper().readTree(got.substring(got.indexOf('{')))).isEqualTo(new ObjectMapper().readTree(
                    "{\"clientCorrelationId\":\"4711\",\"status\":\"N\"," + "\"reason\":\"Insufficient funds in the payer's account\"}"));
        } finally {
            server.stop(0);
        }
    }
}
