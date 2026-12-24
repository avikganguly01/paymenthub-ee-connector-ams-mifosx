package org.mifos.connector.ams.switching;

import com.fasterxml.jackson.databind.node.JsonNodeFactory;

/** {@code errorInformation} as the switch takes it. */
final class SwitchError {

    private SwitchError() {}

    static String json(String code, String description) {
        var error = JsonNodeFactory.instance.objectNode();
        error.putObject("errorInformation").put("errorCode", code).put("errorDescription", description);
        return error.toString();
    }
}
