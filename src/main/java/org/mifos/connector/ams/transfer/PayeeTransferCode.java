package org.mifos.connector.ams.transfer;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.Map;
import java.util.Optional;

/**
 * The Fineract transfer code for a payee's credit: the Mojaloop {@code transferId}.
 *
 * <p>
 * Fineract refuses a second interop {@code CREATE} only when its transfer code matches a posting already on the
 * account. A payee credit job that Zeebe runs again (after a restart between Fineract's answer and the job's
 * completion, a lost complete command, or a job timeout) must therefore send the same code each time, or the account is
 * credited twice. The switch's {@code transferId} identifies the transfer and is the same on every attempt. A flow with
 * no switch request (the GSMA payee flow) uses its {@code transactionId}, which is just as stable.
 */
public final class PayeeTransferCode {

    /** Zeebe variable: the switch's {@code POST /transfers} body, set by connector-mojaloop. */
    public static final String SWITCH_TRANSFER_REQUEST = "switchTransferRequest";

    private static final String TRANSACTION_ID = "transactionId";

    private PayeeTransferCode() {}

    /**
     * The transfer code for the payee credit job with these variables.
     *
     * @return the switch request's {@code transferId}; without a switch request, the {@code transactionId}; empty when
     *         there is neither
     */
    public static Optional<String> of(Map<String, Object> variables, ObjectMapper objectMapper) {
        Optional<String> transferId = switchTransferId(variables, objectMapper);
        if (transferId.isPresent() || variables.get(SWITCH_TRANSFER_REQUEST) != null) {
            return transferId;
        }
        Object transactionId = variables.get(TRANSACTION_ID);
        return transactionId instanceof String id && !id.isBlank() ? Optional.of(id) : Optional.empty();
    }

    private static Optional<String> switchTransferId(Map<String, Object> variables, ObjectMapper objectMapper) {
        Object request = variables.get(SWITCH_TRANSFER_REQUEST);
        if (!(request instanceof String json) || json.isBlank()) {
            return Optional.empty();
        }
        try {
            JsonNode transferId = objectMapper.readTree(json).get("transferId");
            if (transferId == null || !transferId.isTextual() || transferId.asText().isBlank()) {
                return Optional.empty();
            }
            return Optional.of(transferId.asText());
        } catch (JsonProcessingException e) {
            return Optional.empty();
        }
    }
}
