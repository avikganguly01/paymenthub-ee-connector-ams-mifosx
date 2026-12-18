package org.mifos.connector.ams.interop;

import static org.mifos.connector.ams.camel.config.CamelProperties.TRANSFER_ACTION;
import static org.mifos.connector.ams.zeebe.ZeebeVariables.ERROR_CODE;
import static org.mifos.connector.ams.zeebe.ZeebeVariables.ERROR_INFORMATION;
import static org.mifos.connector.ams.zeebe.ZeebeVariables.ERROR_PAYLOAD;
import static org.mifos.connector.ams.zeebe.ZeebeVariables.FINERACT_RESPONSE_BODY;
import static org.mifos.connector.ams.zeebe.ZeebeVariables.TRANSFER_CODE;
import static org.mifos.connector.common.ams.dto.TransferActionType.CREATE;

import java.util.Set;
import org.apache.camel.Exchange;
import org.apache.camel.Processor;
import org.json.JSONObject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * Turns Fineract's refusal of a repeated interop {@code CREATE} into the success it stands for.
 *
 * <p>
 * Fineract refuses a {@code CREATE} whose transfer code already has a posting on the account, before it posts anything.
 * A job retried after the first attempt posted gets that refusal, and the posting it refers to is the one the job asked
 * for: same transfer code, same account. So the job succeeded, and the workflow must go on as if it had, instead of
 * reporting a failure for money that has moved.
 *
 * <p>
 * Fineract 1.14 swaps the two codes: {@code InteropTransferAlreadyCommittedException} carries
 * {@code error.msg.interop.transfer.already.on.hold}. Both codes are accepted, and only for {@code CREATE}.
 */
@Component
public class DuplicateCreateProcessor implements Processor {

    static final Set<String> DUPLICATE_CODES = Set.of("error.msg.interop.transfer.already.committed",
            "error.msg.interop.transfer.already.on.hold");

    private static final Logger logger = LoggerFactory.getLogger(DuplicateCreateProcessor.class);

    @Override
    public void process(Exchange exchange) {
        if (!CREATE.name().equals(exchange.getProperty(TRANSFER_ACTION, String.class))) {
            return;
        }
        Integer status = exchange.getIn().getHeader(Exchange.HTTP_RESPONSE_CODE, Integer.class);
        String errorCode = exchange.getProperty(ERROR_CODE, String.class);
        if (status == null || status < 400 || errorCode == null || !DUPLICATE_CODES.contains(errorCode)) {
            return;
        }
        String transferCode = exchange.getProperty(TRANSFER_CODE, String.class);
        logger.warn("Transfer code {} was already posted (Fineract: {}); a retried CREATE counts as done", transferCode, errorCode);
        exchange.getIn().setHeader(Exchange.HTTP_RESPONSE_CODE, 200);
        exchange.getIn().setBody(new JSONObject().put("transferCode", transferCode).put("alreadyPosted", true).toString());
        exchange.removeProperty(ERROR_CODE);
        exchange.removeProperty(ERROR_INFORMATION);
        exchange.removeProperty(ERROR_PAYLOAD);
        exchange.removeProperty(FINERACT_RESPONSE_BODY);
    }
}
