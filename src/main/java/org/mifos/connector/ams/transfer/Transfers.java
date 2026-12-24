package org.mifos.connector.ams.transfer;

import static org.mifos.connector.ams.zeebe.ZeebeVariables.ERROR_PAYLOAD;
import static org.mifos.connector.ams.zeebe.ZeebeVariables.EXTERNAL_ACCOUNT_ID;
import static org.mifos.connector.ams.zeebe.ZeebeVariables.NOTE;
import static org.mifos.connector.ams.zeebe.ZeebeVariables.TENANT_ID;
import static org.mifos.connector.common.ams.dto.TransferActionType.CREATE;
import static org.mifos.connector.common.worker.JobVariables.requiredText;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.Map;
import java.util.Optional;
import org.mifos.connector.ams.fineract.FineractClient;
import org.mifos.connector.ams.fineract.FineractErrors;
import org.mifos.connector.ams.fineract.FineractRefusedException;
import org.mifos.connector.ams.tenant.TenantNotExistException;
import org.mifos.connector.common.ams.dto.TransferFspRequestDTO;
import org.mifos.connector.common.exception.PaymentHubError;
import org.mifos.connector.common.mojaloop.dto.FspMoneyData;
import org.mifos.connector.common.mojaloop.dto.Party;
import org.mifos.connector.common.mojaloop.dto.TransactionType;
import org.mifos.connector.common.mojaloop.type.InitiatorType;
import org.mifos.connector.common.mojaloop.type.Scenario;
import org.mifos.connector.common.mojaloop.type.TransactionRole;
import org.mifos.connector.common.worker.TransactionFailedException;
import org.springframework.stereotype.Component;

/** What the payer's and the payee's steps have in common. */
@Component
class Transfers {

    private final FineractClient fineract;
    private final ObjectMapper json;

    Transfers(FineractClient fineract, ObjectMapper json) {
        this.fineract = fineract;
        this.json = json;
    }

    /** {@code party} has the account, {@code variables} have the rest. */
    TransferFspRequestDTO request(Map<String, Object> variables, String transactionId, String code, Party party, TransactionRole role) {
        String account = account(variables, party);
        FspMoneyData amount = money(variables, "amount");
        FspMoneyData fee = money(variables, "fspFee");
        FspMoneyData commission = money(variables, "fspCommission");
        if (fee == null && commission == null) {
            return new TransferFspRequestDTO(transactionId, code, account, amount, role);
        }
        TransactionType type = new TransactionType();
        type.setInitiator(TransactionRole.valueOf(requiredText(variables, "initiator")));
        type.setInitiatorType(InitiatorType.valueOf(requiredText(variables, "initiatorType")));
        type.setScenario(Scenario.valueOf(requiredText(variables, "scenario")));
        return new TransferFspRequestDTO(transactionId, code, account, amount, fee, commission, role, type, (String) variables.get(NOTE));
    }

    /** Takes the money from the payer or gives it to the payee. If Fineract has done so before, that is fine too. */
    String create(String tenant, TransferFspRequestDTO request) {
        try {
            return fineract.transfer(tenant, CREATE, request);
        } catch (FineractRefusedException refusal) {
            if (!FineractErrors.isRepeat(refusal.error())) {
                throw refusal;
            }
            return json.createObjectNode().put("transferCode", request.getTransferCode()).put("alreadyPosted", true).toString();
        }
    }

    private FspMoneyData money(Map<String, Object> variables, String name) {
        return json.convertValue(variables.get(name), FspMoneyData.class);
    }

    /** The account that has the party's identifier. If nobody has it any more, the one the quote found. */
    @SuppressWarnings("checkstyle:AvoidHidingCauseException") // it says no more than ours
    private String account(Map<String, Object> variables, Party party) {
        String idType = party.getPartyIdInfo().getPartyIdType().name();
        try {
            return fineract.accountId(requiredText(variables, TENANT_ID), idType, party.getPartyIdInfo().getPartyIdentifier())
                    .or(() -> Optional.ofNullable((String) variables.get(EXTERNAL_ACCOUNT_ID)))
                    .orElseThrow(() -> refused(PaymentHubError.PayerNotFound));
        } catch (TenantNotExistException unknownBank) {
            throw refused(PaymentHubError.PayeeFspNotConfigured);
        }
    }

    static TransactionFailedException refused(PaymentHubError error) {
        return new TransactionFailedException(error.getErrorCode(), error.getErrorDescription()).with(ERROR_PAYLOAD,
                error.getErrorDescription());
    }
}
