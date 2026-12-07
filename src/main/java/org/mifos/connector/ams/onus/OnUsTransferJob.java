package org.mifos.connector.ams.onus;

import static org.mifos.connector.ams.zeebe.ZeebeVariables.CHANNEL_REQUEST;
import static org.mifos.connector.ams.zeebe.ZeebeVariables.ERROR_CODE;
import static org.mifos.connector.ams.zeebe.ZeebeVariables.ERROR_INFORMATION;
import static org.mifos.connector.ams.zeebe.ZeebeVariables.TENANT_ID;
import static org.mifos.connector.ams.zeebe.ZeebeVariables.TRANSACTION_ID;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.math.BigDecimal;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import org.mifos.connector.common.channel.dto.TransactionChannelRequestDTO;
import org.mifos.connector.common.mojaloop.dto.Extension;
import org.mifos.connector.common.mojaloop.dto.PartyIdInfo;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * The {@code onus-transfer-<dfspid>} job (PHEE-486): reads the payment from the job's variables, makes the on-us
 * transfer, and returns the variables the payer flow branches on.
 * <ul>
 * <li>{@code onUsTransferFailed}: false when paid on-us;</li>
 * <li>{@code offUsAllowed}: true when the payee isn't a customer, the bank uses the switch, and the payment isn't one
 * that is paid only on-us. A CLOSEDLOOP bulk row (bulk-processor puts its mode in the request's {@code paymentMode}
 * extension) is paid only on-us, so greenbank's own payments keep their off-us path while its CLOSEDLOOP rows
 * don't;</li>
 * <li>{@code errorCode} / {@code errorInformation}: only for a refusal; none when the payment goes off-us, as the
 * switch may still complete it;</li>
 * <li>{@code destinationFspId}: the payer's bank, when paid on-us. In Payment Hub a DFSP's ID is its tenant name (the
 * payer's {@code fspId} in channel, the worker suffixes, {@code dfspids}); the tenants' {@code fspId} setting is a
 * legacy value Gazelle sets to {@code payerfsp} for every tenant, so it isn't used here.</li>
 * </ul>
 */
public class OnUsTransferJob {

    public static final String ONUS_TRANSFER_FAILED = "onUsTransferFailed";
    public static final String ONUS_TRANSFER_ID = "onUsTransferId";
    public static final String OFF_US_ALLOWED = "offUsAllowed";
    public static final String DESTINATION_FSP_ID = "destinationFspId";
    /** The channel request's extension that names a bulk row's payment mode (set by bulk-processor, PHEE-486). */
    public static final String PAYMENT_MODE_EXTENSION = "paymentMode";
    /** Payment modes paid only on-us: never through the switch, whatever the bank's own setting. */
    static final Set<String> ON_US_ONLY_MODES = Set.of("CLOSEDLOOP");

    private static final Logger logger = LoggerFactory.getLogger(OnUsTransferJob.class);

    private final OnUsTransferService service;
    private final ObjectMapper objectMapper;

    public OnUsTransferJob(OnUsTransferService service, ObjectMapper objectMapper) {
        this.service = service;
        this.objectMapper = objectMapper;
    }

    /** A job that can never succeed: a required variable is missing. Not retried. */
    public static class MissingVariableException extends RuntimeException {

        private static final long serialVersionUID = 1L;

        MissingVariableException(String name) {
            super("missing Zeebe variable " + name);
        }
    }

    public Map<String, Object> handle(Map<String, Object> variables) throws Exception {
        String tenant = required(variables, TENANT_ID);
        String transactionId = required(variables, TRANSACTION_ID);
        TransactionChannelRequestDTO request = objectMapper.readValue(required(variables, CHANNEL_REQUEST),
                TransactionChannelRequestDTO.class);
        OnUsTransferService.Party payer = party(request.getPayer() == null ? null : request.getPayer().getPartyIdInfo(), "payer");
        OnUsTransferService.Party payee = party(request.getPayee() == null ? null : request.getPayee().getPartyIdInfo(), "payee");
        if (request.getAmount() == null) {
            throw new MissingVariableException(CHANNEL_REQUEST + ".amount");
        }
        BigDecimal amount = request.getAmount().getAmountDecimal();
        String currency = request.getAmount().getCurrency();
        if (amount == null) {
            throw new MissingVariableException(CHANNEL_REQUEST + ".amount.amount");
        }
        if (currency == null || currency.isBlank()) {
            throw new MissingVariableException(CHANNEL_REQUEST + ".amount.currency");
        }

        OnUsTransferService.Result result = service.transfer(tenant, payer, payee, amount, currency, transactionId);
        String onUsOnlyMode = onUsOnlyMode(request);
        if (onUsOnlyMode != null && result.failed() && Boolean.TRUE.equals(result.offUsAllowed())) {
            result = OnUsTransferService.Result.notACustomerOnUsOnly(tenant, onUsOnlyMode);
        }
        Map<String, Object> out = new HashMap<>();
        out.put(ONUS_TRANSFER_FAILED, result.failed());
        boolean offUs = Boolean.TRUE.equals(result.offUsAllowed());
        out.put(OFF_US_ALLOWED, offUs);
        if (result.failed() && offUs) {
            logger.debug("Payee of {} is not a customer of {}; the payment goes off-us", transactionId, tenant);
        } else if (result.failed()) {
            out.put(ERROR_CODE, result.errorCode());
            out.put(ERROR_INFORMATION, result.errorInformation());
        } else {
            out.put(DESTINATION_FSP_ID, tenant);
            if (result.transferId() != null) {
                out.put(ONUS_TRANSFER_ID, result.transferId());
            }
        }
        return out;
    }

    /** The request's payment mode when it is one paid only on-us, else null. */
    static String onUsOnlyMode(TransactionChannelRequestDTO request) {
        if (request.getExtensionList() == null || request.getExtensionList().getExtension() == null) {
            return null;
        }
        for (Extension extension : request.getExtensionList().getExtension()) {
            if (extension != null && PAYMENT_MODE_EXTENSION.equals(extension.getKey()) && extension.getValue() != null) {
                String mode = extension.getValue().trim().toUpperCase(Locale.ROOT);
                if (ON_US_ONLY_MODES.contains(mode)) {
                    return mode;
                }
            }
        }
        return null;
    }

    private static String required(Map<String, Object> variables, String name) {
        Object value = variables.get(name);
        if (value == null || String.valueOf(value).isBlank()) {
            throw new MissingVariableException(name);
        }
        return String.valueOf(value);
    }

    private static OnUsTransferService.Party party(PartyIdInfo info, String role) {
        if (info == null || info.getPartyIdType() == null || info.getPartyIdentifier() == null || info.getPartyIdentifier().isBlank()) {
            throw new MissingVariableException(CHANNEL_REQUEST + "." + role + ".partyIdInfo");
        }
        return new OnUsTransferService.Party(info.getPartyIdType().name(), info.getPartyIdentifier());
    }
}
