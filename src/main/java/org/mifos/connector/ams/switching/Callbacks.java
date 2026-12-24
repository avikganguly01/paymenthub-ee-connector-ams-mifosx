package org.mifos.connector.ams.switching;

import static java.nio.charset.StandardCharsets.ISO_8859_1;
import static org.mifos.connector.ams.zeebe.ZeebeVariables.CALLBACK_SUCCESS;
import static org.mifos.connector.ams.zeebe.ZeebeVariables.FINERACT_RESPONSE_BODY;
import static org.mifos.connector.ams.zeebe.ZeebeVariables.TRANSACTION_ID;

import java.util.Map;
import org.mifos.connector.common.webclient.RestClients;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestClient;

/** Tells the sender of a transfer what Fineract answered. */
@Service
public class Callbacks {

    private static final Logger logger = LoggerFactory.getLogger(Callbacks.class);

    private final RestClient http = RestClients.builder().build();

    /** Sent once. The workflow decides what to do after a failure. */
    public Map<String, Object> send(Map<String, Object> variables) {
        return Map.of(CALLBACK_SUCCESS, String.valueOf(sent(variables)));
    }

    private boolean sent(Map<String, Object> variables) {
        Object url = variables.get("X-CallbackURL");
        Object body = variables.get(FINERACT_RESPONSE_BODY);
        if (url == null) {
            logger.warn("No callback sent for transaction {}: there is no X-CallbackURL", variables.get(TRANSACTION_ID));
            return false;
        }
        try {
            RestClient.RequestBodySpec request = http.post().uri(url.toString());
            if (body != null) {
                // as bytes, because Spring writes a text to its debug log
                request.contentType(new MediaType(MediaType.TEXT_PLAIN, ISO_8859_1)).body(body.toString().getBytes(ISO_8859_1));
            }
            request.retrieve().toBodilessEntity(); // any other status than 2xx is thrown
            return true;
        } catch (RuntimeException failure) {
            // not the message, which holds the address
            logger.warn("Callback for transaction {} failed: {}", variables.get(TRANSACTION_ID), failure.getClass().getSimpleName());
            return false;
        }
    }
}
