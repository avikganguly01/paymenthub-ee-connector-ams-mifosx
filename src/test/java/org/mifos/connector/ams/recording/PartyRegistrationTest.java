package org.mifos.connector.ams.recording;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.HashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.test.context.TestPropertySource;

/** The registration is off as shipped; see {@link OtherStepsTest}. */
@TestPropertySource(properties = "interop-party-registration.enabled=true")
class PartyRegistrationTest extends FineractRecording {

    private static final String REGISTER = "interop-party-registration-greenbank";
    private static final String ACCOUNTS = "greenbank GET account:/savingsaccounts";
    private static final Map<String, Object> DONE = Map.of("interopRegistrationFailed", false, "accountCurrency", "UGX");

    private static Map<String, Object> job(String idType, String id) {
        return Map.of("partyIdType", idType, "partyId", id, "account", "000000012", "tenantId", "greenbank");
    }

    private static void accounts() {
        answer("GET", "/savingsaccounts", 200, """
                {"totalFilteredRecords":2,"pageItems":[
                {"accountNo":"000000011","externalId":"acc-other","currency":{"code":"USD"}},
                {"accountNo":"000000012","externalId":"acc-1","currency":{"code":"UGX"}}]}""");
    }

    private static String call(String method, String party) {
        return "greenbank " + method + " interop:/interoperation/parties/" + party;
    }

    private static String register(String party) {
        return call("POST", party) + " application/json " + json("{\"accountId\":\"acc-1\"}");
    }

    @ParameterizedTest
    @CsvSource({ "MSISDN, +27710101999, MSISDN/+27710101999", "ALIAS, my alias, ALIAS/my%20alias" })
    void anIdentifierNobodyHasIsRegistered(String idType, String id, String party) {
        accounts();
        answer("GET", PARTIES, 404, refusal("error.msg.interop.account.not.found"));
        answer("POST", PARTIES, 200, "{\"accountId\":\"acc-1\"}");

        completes(REGISTER, job(idType, id), DONE);
        assertThat(received()).containsExactly(ACCOUNTS, call("GET", party), register(party));
    }

    @Test
    void anIdentifierOfThisAccountIsLeftAsItIs() {
        accounts();
        answer("acc-1");

        completes(REGISTER, job("MSISDN", PHONE), DONE);
        assertThat(received()).containsExactly(ACCOUNTS, call("GET", "MSISDN/" + PHONE));
    }

    @Test
    void anIdentifierOfAnotherAccountIsMovedToThisOne() {
        accounts();
        answer("acc-other");
        answer("DELETE", PARTIES, 200, "{\"accountId\":\"acc-other\"}");
        answer("POST", PARTIES, 200, "{\"accountId\":\"acc-1\"}");

        completes(REGISTER, job("ALIAS", "my alias"), DONE);
        assertThat(received()).containsExactly(ACCOUNTS, call("GET", "ALIAS/my%20alias"), call("DELETE", "ALIAS/my%20alias"),
                register("ALIAS/my%20alias"));
    }

    /** Each refusal ends the step: no later call is made. */
    @ParameterizedTest
    @CsvSource({ "GET, /savingsaccounts, , 1", "DELETE, /interoperation/parties/.*, UGX, 3", "POST, /interoperation/parties/.*, UGX, 4" })
    void aRefusedCallFailsTheRegistration(String method, String path, String currency, int calls) {
        accounts();
        answer("acc-other");
        answer("DELETE", PARTIES, 200, "{}");
        answer("POST", PARTIES, 200, "{}");
        String refusal = refusal("error.msg.interop.transaction.not.allowed");
        answer(method, path, 403, refusal);

        completes(REGISTER, job("MSISDN", PHONE), failed(403, refusal, currency));
        assertThat(received()).hasSize(calls);
    }

    @Test
    void anUnknownAccountFailsTheRegistration() {
        String nothing = "{\"pageItems\":[]}";
        answer("GET", "/savingsaccounts", 200, nothing);

        completes(REGISTER, job("MSISDN", PHONE), failed(404, nothing, null));
        assertThat(received()).containsExactly(ACCOUNTS);
    }

    private static Map<String, Object> failed(int status, String body, String currency) {
        String description = """
                Invalid responseCode %d at interop identifier registration, partyIdType: MSISDN partyId: %s account: 000000012
                Exchange:
                %s""".formatted(status, PHONE, body);
        Map<String, Object> added = new HashMap<>(
                Map.of("interopRegistrationFailed", true, "errorInformation", switchError("2001", description)));
        added.put("accountCurrency", currency);
        return added;
    }

    @Test
    void nothingIsRegisteredAfterAnUnclearLookup() {
        accounts();
        answer("GET", PARTIES, 500, SERVER_ERROR);

        isTriedAgain(REGISTER, job("MSISDN", PHONE), "HTTP 500");
        assertThat(received()).containsExactly(ACCOUNTS, call("GET", "MSISDN/" + PHONE));
    }

    @Test
    void aRegistrationThatStaysUnclearFails() {
        accounts();
        answer("acc-other");
        loseAnswer("DELETE", PARTIES);

        assertVariables(job("MSISDN", PHONE), zeebe.run(REGISTER, job("MSISDN", PHONE), 1, 1).completed(),
                Map.of("interopRegistrationFailed", true, "errorInformation", switchError("2001", NO_ANSWER)));
    }

    @Test
    void anUnknownBankFailsTheRegistration() {
        Map<String, Object> job = new HashMap<>(job("MSISDN", PHONE));
        job.put("tenantId", "nobank");

        completes(REGISTER, job,
                Map.of("interopRegistrationFailed", true, "errorInformation", switchError("2001", "Payee FSP not configured")));
        assertThat(received()).isEmpty();
    }
}
