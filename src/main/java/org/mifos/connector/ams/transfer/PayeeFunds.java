package org.mifos.connector.ams.transfer;

import static java.time.ZoneOffset.UTC;
import static java.time.format.DateTimeFormatter.ISO_DATE_TIME;
import static org.mifos.connector.ams.transfer.PayeeTransferCode.SWITCH_TRANSFER_REQUEST;
import static org.mifos.connector.ams.zeebe.ZeebeVariables.ACCOUNT_HOLDING_INSTITUTION_ID;
import static org.mifos.connector.ams.zeebe.ZeebeVariables.ACCOUNT_NUMBER;
import static org.mifos.connector.ams.zeebe.ZeebeVariables.BOOK_TRANSACTION_ID;
import static org.mifos.connector.ams.zeebe.ZeebeVariables.CHANNEL_REQUEST;
import static org.mifos.connector.ams.zeebe.ZeebeVariables.QUOTE_SWITCH_REQUEST;
import static org.mifos.connector.ams.zeebe.ZeebeVariables.REQUESTED_DATE;
import static org.mifos.connector.ams.zeebe.ZeebeVariables.TENANT_ID;
import static org.mifos.connector.ams.zeebe.ZeebeVariables.TRANSACTION_ID;
import static org.mifos.connector.common.ams.dto.TransferActionType.CREATE;
import static org.mifos.connector.common.mojaloop.type.TransactionRole.PAYEE;
import static org.mifos.connector.common.worker.JobVariables.requiredAsText;
import static org.mifos.connector.common.worker.JobVariables.requiredText;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.HashMap;
import java.util.Map;
import org.mifos.connector.ams.fineract.FineractClient;
import org.mifos.connector.ams.tenant.TenantNotExistException;
import org.mifos.connector.common.ams.dto.LoanRepaymentDTO;
import org.mifos.connector.common.ams.dto.TransferFspRequestDTO;
import org.mifos.connector.common.channel.dto.TransactionChannelRequestDTO;
import org.mifos.connector.common.exception.PaymentHubError;
import org.mifos.connector.common.mojaloop.dto.Party;
import org.mifos.connector.common.mojaloop.dto.QuoteSwitchRequestDTO;
import org.mifos.connector.common.worker.CannotRetryException;
import org.springframework.stereotype.Service;

/** The payee's side: pay into the savings account, or repay the loan. */
@Service
public class PayeeFunds {

    private final FineractClient fineract;
    private final Transfers transfers;
    private final TransferResult result;
    private final ObjectMapper json;

    public PayeeFunds(FineractClient fineract, Transfers transfers, TransferResult result, ObjectMapper json) {
        this.fineract = fineract;
        this.transfers = transfers;
        this.result = result;
        this.json = json;
    }

    /** Credits the payee of the quote. */
    public Map<String, Object> commit(Map<String, Object> variables) throws JsonProcessingException {
        Party payee = json.readValue(requiredText(variables, QUOTE_SWITCH_REQUEST), QuoteSwitchRequestDTO.class).getPayee();
        return credit(variables, variables.get(BOOK_TRANSACTION_ID) == null ? TRANSACTION_ID : BOOK_TRANSACTION_ID, payee);
    }

    /** Credits the payee of the channel request with its amount. */
    public Map<String, Object> deposit(Map<String, Object> variables) throws JsonProcessingException {
        TransactionChannelRequestDTO request = channelRequest(variables);
        Map<String, Object> deposit = new HashMap<>(variables);
        deposit.put("amount", request.getAmount());
        deposit.putAll(Map.of("initiator", "PAYEE", "initiatorType", "CONSUMER", "scenario", "DEPOSIT"));
        return credit(deposit, TRANSACTION_ID, request.getPayee());
    }

    private Map<String, Object> credit(Map<String, Object> variables, String transactionIdName, Party payee)
            throws JsonProcessingException {
        String code = PayeeTransferCode.of(variables, json).orElseThrow(() -> new CannotRetryException(
                "No transfer code: " + SWITCH_TRANSFER_REQUEST + " has no transferId, or transactionId is missing"));
        boolean expired = hasExpired(variables);
        TransferFspRequestDTO credit = transfers.request(variables, requiredAsText(variables, transactionIdName), code, payee, PAYEE);
        String tenant = requiredText(variables, TENANT_ID);
        // an earlier try may have paid before the transfer expired; then Fineract only repeats its answer
        if (expired && !fineract.hasDeposit(tenant, credit.getAccountId(), code)) {
            throw Transfers.refused(PaymentHubError.TransferExpired);
        }
        return result.done(CREATE, code, transfers.create(tenant, credit));
    }

    /** After that time the switch gives the payer the money back. */
    @SuppressWarnings("checkstyle:AvoidHidingCauseException") // ours names the variable
    private boolean hasExpired(Map<String, Object> variables) throws JsonProcessingException {
        Object request = variables.get(SWITCH_TRANSFER_REQUEST);
        String expiration = request == null ? null : json.readTree((String) request).path("expiration").asText(null);
        try {
            return expiration != null && ISO_DATE_TIME.withZone(UTC).parse(expiration, Instant::from).isBefore(Instant.now());
        } catch (DateTimeParseException unreadable) {
            throw new CannotRetryException("The expiration in " + SWITCH_TRANSFER_REQUEST + " can't be read");
        }
    }

    @SuppressWarnings("checkstyle:AvoidHidingCauseException") // it says no more than ours
    public Map<String, Object> repayLoan(Map<String, Object> variables) throws JsonProcessingException {
        Object transactionId = variables.get(TRANSACTION_ID);
        if (transactionId == null || transactionId.toString().isBlank()) {
            throw new CannotRetryException("Missing job variable transactionId");
        }
        LoanRepaymentDTO repayment = new LoanRepaymentDTO(requiredAsText(variables, REQUESTED_DATE), null,
                channelRequest(variables).getAmount().getAmountDecimal().toString(), "en", "dd MMMM yyyy");
        try {
            return result.done(CREATE, null, fineract.repayLoan(requiredText(variables, ACCOUNT_HOLDING_INSTITUTION_ID),
                    requiredAsText(variables, ACCOUNT_NUMBER), json.writeValueAsString(repayment), transactionId.toString()));
        } catch (TenantNotExistException unknownBank) {
            throw Transfers.refused(PaymentHubError.PayeeFspNotConfigured);
        }
    }

    private TransactionChannelRequestDTO channelRequest(Map<String, Object> variables) throws JsonProcessingException {
        return json.readValue(requiredText(variables, CHANNEL_REQUEST), TransactionChannelRequestDTO.class);
    }
}
