package org.mifos.connector.ams.interop;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import org.apache.camel.Exchange;
import org.apache.camel.impl.DefaultCamelContext;
import org.apache.camel.support.DefaultExchange;
import org.json.JSONObject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mifos.connector.ams.transfer.PayeeTransferCode;

/**
 * PHEE-565: with a stable transfer code, Fineract refuses a retried CREATE as a duplicate. The posting it refers to is
 * the one the job asked for, so the job succeeded.
 */
class DuplicateCreateProcessorTest {

    private final DuplicateCreateProcessor processor = new DuplicateCreateProcessor();

    private static Exchange answered(String action, int status, String errorCode) {
        Exchange e = new DefaultExchange(new DefaultCamelContext());
        e.setProperty("transferAction", action);
        e.setProperty("transferCode", "b51ec534-ee48-4575-b6a9-ead2955b8069");
        e.getIn().setHeader(Exchange.HTTP_RESPONSE_CODE, status);
        if (errorCode != null) {
            e.setProperty("errorCode", errorCode);
            e.setProperty("errorInformation", "Transaction with transferCode ... already on hold for account ...");
        }
        e.getIn().setBody("{\"errors\":[]}");
        return e;
    }

    @ParameterizedTest
    @ValueSource(strings = { "error.msg.interop.transfer.already.on.hold", "error.msg.interop.transfer.already.committed" })
    void aRefusedRepeatOfACreateIsASuccess(String fineractCode) {
        Exchange e = answered("CREATE", 403, fineractCode);

        processor.process(e);

        assertThat(e.getIn().getHeader(Exchange.HTTP_RESPONSE_CODE)).isEqualTo(200);
        assertThat(new JSONObject(e.getIn().getBody(String.class)).getString("transferCode"))
                .isEqualTo("b51ec534-ee48-4575-b6a9-ead2955b8069");
        assertThat(e.getProperty("errorCode")).isNull();
        assertThat(e.getProperty("errorInformation")).isNull();
    }

    @Test
    void otherAnswersAreLeftAlone() {
        for (Exchange e : new Exchange[] { answered("PREPARE", 403, "error.msg.interop.transfer.already.on.hold"),
                answered("CREATE", 403, "error.msg.savingsaccount.transaction.insufficient.account.balance"), answered("CREATE", 500, null),
                answered("CREATE", 200, null) }) {
            int before = e.getIn().getHeader(Exchange.HTTP_RESPONSE_CODE, Integer.class);

            processor.process(e);

            assertThat(e.getIn().getHeader(Exchange.HTTP_RESPONSE_CODE)).isEqualTo(before);
            assertThat(e.getIn().getBody(String.class)).isEqualTo("{\"errors\":[]}");
        }
    }

    /** Running the payee credit twice for one transfer posts one deposit, and both runs succeed. */
    @Test
    void aRetriedPayeeCreditPostsOnce() {
        Set<String> postedTransferCodes = new HashSet<>(); // Fineract's duplicate check: one posting per transfer code
        int postings = 0;
        for (int attempt = 1; attempt <= 2; attempt++) {
            String code = PayeeTransferCode
                    .of(Map.of(PayeeTransferCode.SWITCH_TRANSFER_REQUEST, "{\"transferId\":\"b51ec534-ee48-4575-b6a9-ead2955b8069\"}"),
                            new ObjectMapper())
                    .orElseThrow();
            Exchange e;
            if (postedTransferCodes.add(code)) {
                postings++;
                e = answered("CREATE", 200, null);
            } else {
                e = answered("CREATE", 403, "error.msg.interop.transfer.already.on.hold");
            }
            processor.process(e);
            assertThat(e.getIn().getHeader(Exchange.HTTP_RESPONSE_CODE)).as("attempt %d", attempt).isEqualTo(200);
        }
        assertThat(postings).isEqualTo(1);
    }
}
