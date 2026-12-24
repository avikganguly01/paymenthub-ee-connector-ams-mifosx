package org.mifos.connector.ams.switching;

import static org.mifos.connector.ams.zeebe.ZeebeVariables.CHANNEL_REQUEST;
import static org.mifos.connector.ams.zeebe.ZeebeVariables.ERROR_INFORMATION;
import static org.mifos.connector.ams.zeebe.ZeebeVariables.EXTERNAL_ACCOUNT_ID;
import static org.mifos.connector.ams.zeebe.ZeebeVariables.LOCAL_QUOTE_FAILED;
import static org.mifos.connector.ams.zeebe.ZeebeVariables.LOCAL_QUOTE_RESPONSE;
import static org.mifos.connector.ams.zeebe.ZeebeVariables.QUOTE_FAILED;
import static org.mifos.connector.ams.zeebe.ZeebeVariables.QUOTE_SWITCH_REQUEST;
import static org.mifos.connector.ams.zeebe.ZeebeVariables.TENANT_ID;
import static org.mifos.connector.ams.zeebe.ZeebeVariables.TRANSACTION_ID;
import static org.mifos.connector.common.mojaloop.type.ErrorCode.PAYEE_FSP_REJECTED_QUOTE;
import static org.mifos.connector.common.mojaloop.type.ErrorCode.PAYER_FSP_INSUFFICIENT_LIQUIDITY;
import static org.mifos.connector.common.mojaloop.type.TransactionRole.PAYEE;
import static org.mifos.connector.common.mojaloop.type.TransactionRole.PAYER;
import static org.mifos.connector.common.worker.JobVariables.requiredText;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.math.BigDecimal;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.mifos.connector.ams.fineract.FineractClient;
import org.mifos.connector.ams.fineract.FineractRefusedException;
import org.mifos.connector.ams.properties.AmsLocalProperties;
import org.mifos.connector.ams.tenant.TenantNotExistException;
import org.mifos.connector.common.ams.dto.QuoteFspRequestDTO;
import org.mifos.connector.common.ams.dto.QuoteFspResponseDTO;
import org.mifos.connector.common.channel.dto.TransactionChannelRequestDTO;
import org.mifos.connector.common.exception.PaymentHubError;
import org.mifos.connector.common.mojaloop.dto.FspMoneyData;
import org.mifos.connector.common.mojaloop.dto.MoneyData;
import org.mifos.connector.common.mojaloop.dto.Party;
import org.mifos.connector.common.mojaloop.dto.QuoteSwitchRequestDTO;
import org.mifos.connector.common.mojaloop.dto.TransactionType;
import org.mifos.connector.common.mojaloop.type.AmountType;
import org.mifos.connector.common.mojaloop.type.InitiatorType;
import org.mifos.connector.common.mojaloop.type.Scenario;
import org.mifos.connector.common.mojaloop.type.TransactionRole;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestClientResponseException;

/** What the payer's and the payee's bank charge for a payment. */
@Service
public class Quotes {

    private final FineractClient fineract;
    private final AmsLocalProperties ams;
    private final ObjectMapper json;

    public Quotes(FineractClient fineract, AmsLocalProperties ams, ObjectMapper json) {
        this.fineract = fineract;
        this.ams = ams;
        this.json = json;
    }

    public Map<String, Object> payer(Map<String, Object> variables) throws JsonProcessingException {
        if (!ams.enabled()) {
            return Map.of(LOCAL_QUOTE_FAILED, false);
        }
        TransactionChannelRequestDTO request = json.readValue(requiredText(variables, CHANNEL_REQUEST), TransactionChannelRequestDTO.class);
        return quote(variables, PAYER, request.getPayer(), request.getAmount(), AmountType.SEND, request.getTransactionType());
    }

    public Map<String, Object> payee(Map<String, Object> variables) throws JsonProcessingException {
        QuoteSwitchRequestDTO request = json.readValue(requiredText(variables, QUOTE_SWITCH_REQUEST), QuoteSwitchRequestDTO.class);
        if (!ams.enabled()) {
            return free(request.getAmount().getCurrency());
        }
        TransactionType type = new TransactionType();
        type.setInitiator(PAYEE);
        type.setInitiatorType(InitiatorType.CONSUMER);
        type.setScenario(Scenario.DEPOSIT);
        return quote(variables, PAYEE, request.getPayee(), request.getAmount(), request.getAmountType(), type);
    }

    public Map<String, Object> payerFailed(Map<String, Object> variables) {
        return failed(PAYER, variables, (String) variables.get(ERROR_INFORMATION));
    }

    public Map<String, Object> payeeFailed(Map<String, Object> variables) {
        return failed(PAYEE, variables, (String) variables.get(ERROR_INFORMATION));
    }

    private Map<String, Object> quote(Map<String, Object> variables, TransactionRole role, Party party, MoneyData amount,
            AmountType amountType, TransactionType type) throws JsonProcessingException {
        String tenant = requiredText(variables, TENANT_ID);
        String accountId;
        QuoteFspResponseDTO quote;
        try {
            Optional<String> account = fineract.accountId(tenant, party.getPartyIdInfo().getPartyIdType().name(),
                    party.getPartyIdInfo().getPartyIdentifier());
            if (account.isEmpty()) {
                return failed(role, variables, "No account has this identifier");
            }
            accountId = account.get();
            quote = fineract.quote(tenant,
                    new QuoteFspRequestDTO((String) variables.get(TRANSACTION_ID), UUID.randomUUID().toString(),
                            UUID.randomUUID().toString(), accountId, new FspMoneyData(amount.getAmountDecimal(), amount.getCurrency()),
                            amountType, role, type));
        } catch (TenantNotExistException unknownBank) {
            return failed(role, variables, PaymentHubError.PayeeFspNotConfigured.getErrorDescription());
        } catch (FineractRefusedException refusal) {
            RestClientResponseException answer = (RestClientResponseException) refusal.getCause();
            return failed(role, variables, "Invalid responseCode %d for quote on %s side, transactionId: %s Message: %s"
                    .formatted(refusal.error().status(), role, variables.get(TRANSACTION_ID), answer.getResponseBodyAsString()));
        }
        Map<String, Object> result = result(quote);
        result.put(EXTERNAL_ACCOUNT_ID, accountId);
        result.put(role == PAYER ? LOCAL_QUOTE_FAILED : QUOTE_FAILED, false);
        return result;
    }

    private static Map<String, Object> failed(TransactionRole role, Map<String, Object> variables, String description) {
        boolean payer = role == PAYER;
        String code = String.valueOf((payer ? PAYER_FSP_INSUFFICIENT_LIQUIDITY : PAYEE_FSP_REJECTED_QUOTE).getCode());
        return Map.of(payer ? LOCAL_QUOTE_FAILED : QUOTE_FAILED, true, ERROR_INFORMATION, SwitchError.json(code, description));
    }

    /** Without Fineract (ams.local.enabled=false). */
    private Map<String, Object> free(String currency) throws JsonProcessingException {
        QuoteFspResponseDTO quote = new QuoteFspResponseDTO();
        quote.setFspFee(new FspMoneyData(BigDecimal.ZERO, currency));
        quote.setFspCommission(new FspMoneyData(BigDecimal.ZERO, currency));
        Map<String, Object> result = result(quote);
        result.put(QUOTE_FAILED, false);
        return result;
    }

    private Map<String, Object> result(QuoteFspResponseDTO quote) throws JsonProcessingException {
        Map<String, Object> result = new HashMap<>();
        result.put(LOCAL_QUOTE_RESPONSE, json.writeValueAsString(quote));
        result.put("fspFee", quote.getFspFee());
        result.put("fspCommission", quote.getFspCommission());
        return result;
    }
}
