package org.mifos.connector.ams.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.mifos.connector.ams.fineract.FineractClient;
import org.springframework.http.ResponseEntity;

/** PHEE-493: the request is checked before the 202. */
class BatchAuthorizationRequestTest {

    private static final String BODY = "{\"batchID\":\"b-1\",\"payerIdentifier\":\"0413509790\",\"currency\":\"USD\",\"amount\":\"250.75\"}";

    private final FineractClient fineract = mock(FineractClient.class);
    private final BatchAuthorizationController controller = new BatchAuthorizationController(fineract, new ObjectMapper(), "MSISDN");

    @AfterEach
    void stop() {
        controller.finishChecks();
    }

    private ResponseEntity<String> request(String command, String correlationId, String tenant, String body) {
        return controller.authorize("b-1", command, correlationId, null, "http://localhost:1/callback", tenant,
                body.getBytes(StandardCharsets.UTF_8));
    }

    @Test
    void aCompleteRequestIsAccepted_andThePayerIsLookedUpInItsTenant() {
        assertThat(request("authorize", "4711", "greenbank", BODY).getStatusCode().value()).isEqualTo(202);

        verify(fineract, timeout(5000)).accountId("greenbank", "MSISDN", "0413509790");
    }

    @Test
    void theCallersIdentifierTypeWins() {
        request("authorize", "4711", "greenbank", BODY.replace("}", ",\"payerIdentifierType\":\"ACCOUNT_ID\"}"));

        verify(fineract, timeout(5000)).accountId(any(), eq("ACCOUNT_ID"), any());
    }

    @Test
    void anIncompleteRequestIs400_andNothingIsChecked() {
        for (ResponseEntity<String> answer : List.of(request("approve", "4711", "greenbank", BODY),
                request("authorize", null, "greenbank", BODY), request("authorize", "4711", null, BODY),
                request("authorize", "4711", "greenbank", BODY.replace("250.75", "-1")), request("authorize", "4711", "greenbank", "{}"),
                request("authorize", "4711", "greenbank", "<AuthorizationRequest><amount>1</amount></AuthorizationRequest>"))) {
            assertThat(answer.getStatusCode().value()).isEqualTo(400);
        }
        controller.finishChecks();
        verifyNoInteractions(fineract);
    }
}
