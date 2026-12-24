package org.mifos.connector.ams.transfer;

import static org.mifos.connector.ams.zeebe.ZeebeVariables.CHANNEL_REQUEST;
import static org.mifos.connector.ams.zeebe.ZeebeVariables.EXTERNAL_ACCOUNT_ID;
import static org.mifos.connector.ams.zeebe.ZeebeVariables.TENANT_ID;
import static org.mifos.connector.ams.zeebe.ZeebeVariables.TRANSACTION_ID;
import static org.mifos.connector.ams.zeebe.ZeebeVariables.TRANSFER_CODE;
import static org.mifos.connector.common.ams.dto.TransferActionType.PREPARE;
import static org.mifos.connector.common.ams.dto.TransferActionType.RELEASE;
import static org.mifos.connector.common.mojaloop.type.TransactionRole.PAYEE;
import static org.mifos.connector.common.mojaloop.type.TransactionRole.PAYER;
import static org.mifos.connector.common.worker.JobVariables.requiredAsText;
import static org.mifos.connector.common.worker.JobVariables.requiredText;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.Map;
import org.mifos.connector.ams.fineract.FineractClient;
import org.mifos.connector.ams.fineract.FineractErrors;
import org.mifos.connector.ams.fineract.FineractRefusedException;
import org.mifos.connector.common.ams.dto.TransferFspRequestDTO;
import org.mifos.connector.common.channel.dto.TransactionChannelRequestDTO;
import org.mifos.connector.common.mojaloop.dto.Party;
import org.mifos.connector.common.mojaloop.type.TransactionRole;
import org.mifos.connector.common.worker.CannotRetryException;
import org.springframework.stereotype.Service;

/** The payer's side: hold the money, take it, or give it back. */
@Service
public class PayerFunds {

    private final FineractClient fineract;
    private final Transfers transfers;
    private final TransferResult result;
    private final ObjectMapper json;

    public PayerFunds(FineractClient fineract, Transfers transfers, TransferResult result, ObjectMapper json) {
        this.fineract = fineract;
        this.transfers = transfers;
        this.result = result;
        this.json = json;
    }

    /** Every try goes through the same keys, so after a lost answer Fineract makes no second hold. */
    @SuppressWarnings("checkstyle:AvoidHidingCauseException") // it says no more than ours
    public Map<String, Object> hold(Map<String, Object> variables) throws JsonProcessingException {
        String code = requiredAsText(variables, TRANSACTION_ID);
        String answer;
        try {
            answer = fineract.transfer(requiredText(variables, TENANT_ID), PREPARE, transfer(variables, code, PAYER));
        } catch (FineractRefusedException refusal) {
            if (FineractErrors.isRepeat(refusal.error())) {
                // held without our key by an older version, or by a try that Fineract has stored as a server error
                throw new CannotRetryException("Fineract already has a hold for this payment, so the money is probably held. "
                        + "Look at the payer's account in Fineract. Trying again gets the same answer.");
            }
            throw refusal;
        }
        return "api".equals(variables.get("processType")) ? result.doneApi(code, answer) : result.done(PREPARE, code, answer);
    }

    public Map<String, Object> book(Map<String, Object> variables) throws JsonProcessingException {
        String code = codeOfTheHold(variables);
        return result.doneApi(code, transfers.create(requiredText(variables, TENANT_ID), transfer(variables, code, PAYER)));
    }

    public Map<String, Object> release(Map<String, Object> variables) throws JsonProcessingException {
        String tenant = requiredText(variables, TENANT_ID);
        String code = codeOfTheHold(variables);
        TransferFspRequestDTO release = transfer(variables, code, PAYEE);
        String answer;
        try {
            answer = fineract.transfer(tenant, RELEASE, release);
        } catch (FineractRefusedException refusal) {
            // the hold can also be on another account, or gone because the money was booked
            Object heldOn = variables.get(EXTERNAL_ACCOUNT_ID);
            if (!FineractErrors.isNoSuchHold(refusal.error()) || (heldOn != null && !heldOn.equals(release.getAccountId()))
                    || fineract.hasWithdrawal(tenant, release.getAccountId(), code)) {
                throw refusal;
            }
            answer = json.createObjectNode().put("transferCode", code).toString();
        }
        return result.done(RELEASE, code, answer);
    }

    /** The job's code counts: a hold made by an older version has a random one. */
    private static String codeOfTheHold(Map<String, Object> variables) {
        return requiredAsText(variables, variables.get(TRANSFER_CODE) == null ? TRANSACTION_ID : TRANSFER_CODE);
    }

    private TransferFspRequestDTO transfer(Map<String, Object> variables, String code, TransactionRole role)
            throws JsonProcessingException {
        Party payer = json.readValue(requiredText(variables, CHANNEL_REQUEST), TransactionChannelRequestDTO.class).getPayer();
        return transfers.request(variables, requiredAsText(variables, TRANSACTION_ID), code, payer, role);
    }
}
