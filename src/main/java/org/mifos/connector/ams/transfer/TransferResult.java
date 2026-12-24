package org.mifos.connector.ams.transfer;

import static org.mifos.connector.ams.zeebe.ZeebeVariables.ACTION_FAILURE_MAP;
import static org.mifos.connector.ams.zeebe.ZeebeVariables.ERROR_CODE;
import static org.mifos.connector.ams.zeebe.ZeebeVariables.ERROR_INFORMATION;
import static org.mifos.connector.ams.zeebe.ZeebeVariables.ERROR_PAYLOAD;
import static org.mifos.connector.ams.zeebe.ZeebeVariables.FINERACT_RESPONSE_BODY;
import static org.mifos.connector.ams.zeebe.ZeebeVariables.TRANSFER_CODE;
import static org.mifos.connector.ams.zeebe.ZeebeVariables.TRANSFER_CREATE_FAILED;
import static org.mifos.connector.ams.zeebe.ZeebeVariables.TRANSFER_PREPARE_FAILED;
import static org.mifos.connector.ams.zeebe.ZeebeVariables.TRANSFER_RESPONSE_PREFIX;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.HashMap;
import java.util.Map;
import org.mifos.connector.ams.errorhandler.ErrorTranslator;
import org.mifos.connector.common.ams.dto.TransferActionType;
import org.springframework.stereotype.Component;

/** The workflow variables after a transfer. {@code answer} is Fineract's, as sent. */
@Component
public class TransferResult {

    private final ErrorTranslator errorTranslator;
    private final ObjectMapper json;

    public TransferResult(ErrorTranslator errorTranslator, ObjectMapper json) {
        this.errorTranslator = errorTranslator;
        this.json = json;
    }

    Map<String, Object> done(TransferActionType action, String code, String answer) {
        Map<String, Object> result = new HashMap<>();
        result.put(TRANSFER_CREATE_FAILED, false);
        result.put(ACTION_FAILURE_MAP.get(action.name()), false);
        result.put(TRANSFER_RESPONSE_PREFIX + "-" + action, answer);
        result.put(FINERACT_RESPONSE_BODY, answer);
        if (action == TransferActionType.PREPARE) {
            result.put(TRANSFER_CODE, code);
        }
        return result;
    }

    /** What a booking gives, and a hold with {@code processType=api}. */
    Map<String, Object> doneApi(String code, String answer) throws JsonProcessingException {
        return Map.of(TRANSFER_PREPARE_FAILED, false, TRANSFER_CREATE_FAILED, false, TRANSFER_CODE,
                json.readTree(answer).path("transferCode").asText(code), FINERACT_RESPONSE_BODY, answer);
    }

    /** For StepHandler: {@code variables} are the job's, with the refusal's on top. */
    public Map<String, Object> failed(Map<String, Object> variables, TransferActionType action) {
        Map<String, Object> result = error(variables);
        result.put(TRANSFER_CREATE_FAILED, true);
        result.put(ACTION_FAILURE_MAP.get(action.name()), true);
        return result;
    }

    /** The error variables, in Payment Hub's codes where it has one. */
    public Map<String, Object> error(Map<String, Object> variables) {
        Map<String, Object> result = new HashMap<>();
        result.put(ERROR_CODE, variables.get(ERROR_CODE));
        result.put(ERROR_INFORMATION, variables.get(ERROR_INFORMATION));
        result.put(ERROR_PAYLOAD, variables.get(ERROR_PAYLOAD));
        errorTranslator.translateError(result);
        result.put(FINERACT_RESPONSE_BODY, variables.get(ERROR_PAYLOAD));
        return result;
    }
}
