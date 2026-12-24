package org.mifos.connector.ams.switching;

import static org.mifos.connector.ams.zeebe.ZeebeVariables.ACCOUNT_HOLDING_INSTITUTION_ID;
import static org.mifos.connector.ams.zeebe.ZeebeVariables.ACCOUNT_IDENTIFIER;
import static org.mifos.connector.ams.zeebe.ZeebeVariables.ACCOUNT_NUMBER;
import static org.mifos.connector.ams.zeebe.ZeebeVariables.CHANNEL_REQUEST;
import static org.mifos.connector.ams.zeebe.ZeebeVariables.EXTERNAL_ACCOUNT_ID;
import static org.mifos.connector.ams.zeebe.ZeebeVariables.REQUESTED_DATE;
import static org.mifos.connector.ams.zeebe.ZeebeVariables.TENANT_ID;
import static org.mifos.connector.common.worker.JobVariables.requiredText;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.Map;
import org.mifos.connector.ams.zeebe.ZeebeUtil;
import org.mifos.connector.common.gsma.dto.GsmaTransfer;
import org.springframework.stereotype.Service;

/** Reads from a GSMA transfer whether the payee is a savings or a loan account. Asks Fineract nothing. */
@Service
public class AccountIdentifiers {

    private final ZeebeUtil zeebeUtil;
    private final ObjectMapper json;

    public AccountIdentifiers(ZeebeUtil zeebeUtil, ObjectMapper json) {
        this.zeebeUtil = zeebeUtil;
        this.json = json;
    }

    public Map<String, Object> identify(Map<String, Object> variables) throws JsonProcessingException {
        GsmaTransfer transfer = json.readValue(requiredText(variables, CHANNEL_REQUEST), GsmaTransfer.class);
        String payee = transfer.getPayee().get(0).getPartyIdIdentifier();
        String prefix = zeebeUtil.accountPrefix(payee);
        String number = prefix.isEmpty() ? "" : payee.substring(prefix.length());
        String bank = requiredText(variables, ACCOUNT_HOLDING_INSTITUTION_ID);
        return Map.of(ACCOUNT_IDENTIFIER, prefix, ACCOUNT_NUMBER, number, EXTERNAL_ACCOUNT_ID, number, TENANT_ID, bank, "payeeTenantId",
                bank, "transferAction", "CREATE", REQUESTED_DATE, ZeebeUtil.getCurrentDate(transfer.getRequestDate(), "dd MMMM yyyy"),
                CHANNEL_REQUEST, zeebeUtil.convertGsmaTransfertoTransactionChannel(transfer, number));
    }
}
