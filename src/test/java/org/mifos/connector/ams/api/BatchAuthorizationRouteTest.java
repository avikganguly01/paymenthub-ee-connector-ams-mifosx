package org.mifos.connector.ams.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Optional;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mifos.connector.ams.fineract.FineractClient;

/**
 * PHEE-493: when the payer's account can't be looked up, or isn't found, the caller still gets an N on its callback
 * URL, so its batch doesn't wait for an answer that never comes.
 */
class BatchAuthorizationRouteTest {

    private final FineractClient fineract = mock(FineractClient.class);
    private final BatchAuthorizationController controller = new BatchAuthorizationController(fineract, new ObjectMapper(), "MSISDN");
    private final BlockingQueue<String> received = new LinkedBlockingQueue<>();
    private HttpServer server;

    @BeforeEach
    void callbackReceiver() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/callback", exchange -> {
            received.add(exchange.getRequestHeaders().getFirst("Content-Type") + " "
                    + new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            exchange.sendResponseHeaders(200, -1);
            exchange.close();
        });
        server.start();
    }

    @AfterEach
    void stop() {
        controller.finishChecks();
        server.stop(0);
    }

    private int authorize() {
        String body = "{\"payerIdentifier\":\"0413509790\",\"currency\":\"USD\",\"amount\":\"250.75\"}";
        String callbackUrl = "http://127.0.0.1:" + server.getAddress().getPort() + "/callback";
        return controller.authorize("b-1", "authorize", "4711", callbackUrl, null, "greenbank", body.getBytes(StandardCharsets.UTF_8))
                .getStatusCode().value();
    }

    private JsonNode answer() throws Exception {
        assertThat(authorize()).isEqualTo(202);
        String posted = received.poll(5, TimeUnit.SECONDS);
        assertThat(posted).startsWith("application/json ");
        return new ObjectMapper().readTree(posted.substring(posted.indexOf('{')));
    }

    @Test
    void aFailedLookupIsAnsweredN() throws Exception {
        when(fineract.accountId(any(), any(), any())).thenThrow(new IllegalStateException("Fineract is down"));

        JsonNode answer = answer();

        assertThat(answer.get("clientCorrelationId").asText()).isEqualTo("4711");
        assertThat(answer.get("status").asText()).isEqualTo("N");
        assertThat(answer.get("reason").asText()).isEqualTo("The payer's bank couldn't check the payer's account");
    }

    @Test
    void aPayerWithNoAccountIsAnsweredN() throws Exception {
        when(fineract.accountId(any(), any(), any())).thenReturn(Optional.empty());

        JsonNode answer = answer();

        assertThat(answer.get("status").asText()).isEqualTo("N");
        assertThat(answer.get("reason").asText()).isEqualTo("The payer has no account at this bank");
    }

    @Test
    void whenTooManyChecksWaitABatchIsRefusedAndNotChecked() throws Exception {
        CountDownLatch fineractAnswers = new CountDownLatch(1);
        when(fineract.accountId(any(), any(), any())).thenAnswer(call -> {
            fineractAnswers.await();
            return Optional.empty();
        });

        int accepted = 0;
        while (accepted < 5000 && authorize() == 202) {
            accepted++;
        }
        fineractAnswers.countDown();

        assertThat(accepted).isEqualTo(1010);
        for (int i = 0; i < accepted; i++) {
            assertThat(received.poll(5, TimeUnit.SECONDS)).isNotNull();
        }
        assertThat(received.poll(200, TimeUnit.MILLISECONDS)).isNull();
    }
}
