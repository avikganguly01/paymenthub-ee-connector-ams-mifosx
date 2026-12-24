package org.mifos.connector.ams.transfer;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.HashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** PHEE-565: a retried payee credit sent Fineract a new random transfer code, so the payee was credited again. */
class PayeeTransferCodeTest {

    private final ObjectMapper objectMapper = new ObjectMapper();

    private static Map<String, Object> jobVariables(String switchTransferRequest, String transactionId) {
        Map<String, Object> variables = new HashMap<>();
        if (switchTransferRequest != null) {
            variables.put(PayeeTransferCode.SWITCH_TRANSFER_REQUEST, switchTransferRequest);
        }
        if (transactionId != null) {
            variables.put("transactionId", transactionId);
        }
        return variables;
    }

    @Test
    void everyAttemptOfOneTransferGetsTheSwitchTransferId() {
        Map<String, Object> variables = jobVariables(
                "{\"transferId\":\"b51ec534-ee48-4575-b6a9-ead2955b8069\",\"payerFsp\":\"greenbank\",\"payeeFsp\":\"bluebank\"}",
                "e8d5a3c6-0000-4000-8000-000000000001");

        String first = PayeeTransferCode.of(variables, objectMapper).orElseThrow();
        String retried = PayeeTransferCode.of(variables, objectMapper).orElseThrow();

        assertThat(first).isEqualTo("b51ec534-ee48-4575-b6a9-ead2955b8069").isEqualTo(retried);
    }

    @Test
    void withoutASwitchRequestTheTransactionIdIsTheCode() {
        assertThat(PayeeTransferCode.of(jobVariables(null, "gsma-tx-1"), objectMapper)).contains("gsma-tx-1");
    }

    @Test
    void aSwitchRequestWithNoUsableTransferIdGivesNoCode_notTheTransactionId() {
        // the transactionId isn't unique per transfer in a Mojaloop flow (a re-quote shares it), so don't fall back
        assertThat(PayeeTransferCode.of(jobVariables("{\"payerFsp\":\"greenbank\"}", "tx-1"), objectMapper)).isEmpty();
        assertThat(PayeeTransferCode.of(jobVariables("not json", "tx-1"), objectMapper)).isEmpty();
        assertThat(PayeeTransferCode.of(jobVariables("{\"transferId\":\" \"}", "tx-1"), objectMapper)).isEmpty();
        assertThat(PayeeTransferCode.of(jobVariables(null, null), objectMapper)).isEmpty();
    }
}
