package org.mifos.connector.ams.recording;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static org.assertj.core.api.Assertions.assertThat;

import com.github.tomakehurst.wiremock.http.Fault;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;

/** Quotes, party lookups, account identifiers and the callback. */
class OtherStepsTest extends FineractRecording {

    private static final String QUOTES = "/interoperation/quotes";
    private static final String LOOK_UP = "party-lookup-local-greenbank";
    private static final String CALLBACK = "send-callback";

    @Test
    void theseStepsAreServed() {
        List<String> jobTypes = new ArrayList<>(List.of("block-funds", "book-funds", "release-block", "send-callback"));
        for (String step : List.of("payer-local-quote", "payee-quote", "payee-commit-transfer", "payee-deposit-transfer",
                "payee-loan-transfer", "onus-transfer", "party-lookup-local", "interop-party-registration", "account-identifier")) {
            jobTypes.addAll(List.of(step + "-greenbank", step + "-bluebank"));
        }
        assertThat(zeebe.jobTypes()).containsExactlyInAnyOrderElementsOf(jobTypes);
    }

    enum Quote {

        PAYER("payer-local-quote-greenbank", "localQuoteFailed", "4001"), //
        PAYEE("payee-quote-greenbank", "quoteFailed", "5103");

        final String jobType;
        final String failureFlag;
        final String errorCode;

        Quote(String jobType, String failureFlag, String errorCode) {
            this.jobType = jobType;
            this.failureFlag = failureFlag;
            this.errorCode = errorCode;
        }

        Map<String, Object> job(String idType, String id) {
            String customer = "{\"partyIdInfo\":{\"partyIdType\":\"%s\",\"partyIdentifier\":\"%s\"}}".formatted(idType, id);
            String other = "{\"partyIdInfo\":{\"partyIdType\":\"MSISDN\",\"partyIdentifier\":\"0711000000\"}}";
            return Map.of("transactionId", "tx-1", "tenantId", "greenbank", this == PAYER ? "channelRequest" : "quoteSwitchRequest", """
                    {"payer":%s,"payee":%s,"amountType":"SEND","amount":{"amount":"100.10","currency":"USD"}}"""
                    .formatted(this == PAYER ? customer : other, this == PAYER ? other : customer));
        }

        /** {@code account} is a piece of JSON. */
        String request(String account) {
            return "greenbank POST interop:" + QUOTES + " application/json " + json("""
                    {"transactionCode":"tx-1","requestCode":"random","quoteCode":"random",%s"amount":{"amount":100.10,"currency":"USD"},
                    "amountType":"SEND","transactionRole":"%s"%s}""".formatted(account, name(), this == PAYER ? ""
                    : ",\"transactionType\":{\"initiator\":\"PAYEE\",\"initiatorType\":\"CONSUMER\",\"scenario\":\"DEPOSIT\"}"));
        }

        Map<String, Object> done(String answer, Map<String, Object> fee, Map<String, Object> commission) {
            Map<String, Object> added = new HashMap<>(
                    Map.of("externalAccountId", "acc-1", "localQuoteResponse", answer, failureFlag, false));
            added.put("fspFee", fee);
            added.put("fspCommission", commission);
            return added;
        }

        Map<String, Object> refused(int status, String body) {
            String description = "Invalid responseCode %d for quote on %s side, transactionId: tx-1 Message: %s".formatted(status, name(),
                    body);
            return Map.of(failureFlag, true, "errorInformation",
                    text(Map.of("errorInformation", Map.of("errorCode", errorCode, "errorDescription", description))));
        }
    }

    /** {@link #received}, with "random" for the IDs the connector makes up. */
    private static List<String> receivedByQuotes() {
        return received().stream().map(sent -> sent.replaceAll("[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}", "random")).toList();
    }

    @ParameterizedTest
    @EnumSource
    void aQuoteWithFees(Quote quote) {
        String answer = """
                {"quoteCode":"q","state":"ACCEPTED","fspFee":{"amount":1.50,"currency":"USD"},"fspCommission":{"amount":0.25,"currency":"USD"}}""";
        answer("acc-1");
        answer("POST", QUOTES, 200, answer);

        completes(quote.jobType, quote.job("MSISDN", PHONE), quote.done(answer, Map.of("amount", new BigDecimal("1.5"), "currency", "USD"),
                Map.of("amount", new BigDecimal("0.25"), "currency", "USD")));
        assertThat(receivedByQuotes()).containsExactly("greenbank GET interop:/interoperation/parties/MSISDN/" + PHONE,
                quote.request("\"accountId\":\"acc-1\","));
    }

    @ParameterizedTest
    @EnumSource
    void aQuoteWithoutFees(Quote quote) {
        String answer = "{\"quoteCode\":\"q\",\"state\":\"ACCEPTED\"}";
        answer("acc-1");
        answer("POST", QUOTES, 200, answer);

        completes(quote.jobType, quote.job("ALIAS", "my alias"), quote.done(answer, null, null));
        assertThat(receivedByQuotes()).containsExactly("greenbank GET interop:/interoperation/parties/ALIAS/my%20alias",
                quote.request("\"accountId\":\"acc-1\","));
    }

    @ParameterizedTest
    @EnumSource
    void aRefusedQuote(Quote quote) {
        String refusal = refusal("error.msg.interop.transaction.not.allowed");
        answer("acc-1");
        answer("POST", QUOTES, 403, refusal);

        completes(quote.jobType, quote.job("MSISDN", PHONE), quote.refused(403, refusal));
        assertThat(received()).hasSize(2);
    }

    /** The text is not compared: it comes from the quote that today is requested all the same. */
    @ParameterizedTest
    @EnumSource
    void aQuoteForAnUnknownAccountIsRefused(Quote quote) {
        answer("GET", PARTIES, 404, refusal("error.msg.interop.account.not.found"));
        answer("POST", QUOTES, 400, refusal("validation.msg.interoperation.quote.accountId.cannot.be.blank"));

        Map<String, Object> completed = completed(quote.jobType, quote.job("MSISDN", PHONE));

        assertThat(completed).containsEntry(quote.failureFlag, true);
        assertThat((String) completed.get("errorInformation")).contains("\"errorCode\":\"" + quote.errorCode + "\"");
    }

    @ParameterizedTest
    @EnumSource
    void today_aQuoteIsRequestedWithoutAnAccountWhenTheLookupFails(Quote quote) {
        answer("POST", QUOTES, 200, "{}");
        for (int status : List.of(404, 500)) {
            FINERACT.resetRequests();
            answer("GET", PARTIES, status, SERVER_ERROR);

            assertThat(completed(quote.jobType, quote.job("MSISDN", PHONE))).containsEntry(quote.failureFlag, false);
            assertThat(receivedByQuotes()).containsExactly("greenbank GET interop:/interoperation/parties/MSISDN/" + PHONE,
                    quote.request(""));
        }
    }

    @ParameterizedTest
    @EnumSource
    void today_aServerErrorIsARefusedQuote(Quote quote) {
        answer("acc-1");
        answer("POST", QUOTES, 502, GATEWAY_ERROR);
        completes(quote.jobType, quote.job("MSISDN", PHONE), quote.refused(502, GATEWAY_ERROR));
        assertThat(received()).hasSize(2);

        answer("GET", PARTIES, 502, GATEWAY_ERROR);
        assertThat(zeebe.run(quote.jobType, quote.job("MSISDN", PHONE))).isEqualTo(TOLD_NOTHING);
    }

    @ParameterizedTest
    @EnumSource
    void today_noAnswerToAQuoteIsNotReported(Quote quote) {
        assertThat(runWhileFineractIsDown(quote.jobType, quote.job("MSISDN", PHONE))).isEqualTo(TOLD_NOTHING);

        answer("acc-1");
        loseAnswer("POST", QUOTES);
        assertThat(zeebe.run(quote.jobType, quote.job("MSISDN", PHONE))).isEqualTo(TOLD_NOTHING);
    }

    @ParameterizedTest
    @EnumSource
    void today_aQuoteFromAnUnknownBankSetsNoFailureFlag(Quote quote) {
        Map<String, Object> job = new HashMap<>(quote.job("MSISDN", PHONE));
        job.put("tenantId", "nobank");

        completes(quote.jobType, job, unknownBank());
        assertThat(received()).isEmpty();
    }

    private static void client(String client) {
        answer("acc-1");
        answer("GET", "/interoperation/accounts/acc-1", 200, "{\"accountId\":\"acc-1\",\"clientId\":7}");
        answer("GET", "/clients/7", 200, client);
    }

    private static Map<String, Object> lookUp(String idType, String id) {
        return Map.of("partyIdType", idType, "partyId", id, "tenantId", "bluebank", "payeeTenantId", "greenbank");
    }

    private static Map<String, Object> found(String idType, String id, String name, String value) {
        return Map.of("payeePartyResponse",
                "{\"partyIdInfo\":{\"partyIdType\":\"%s\",\"partyIdentifier\":\"%s\",\"fspId\":\"payerfsp\"},\"%s\":%s}".formatted(idType,
                        id, name, value));
    }

    @ParameterizedTest
    @CsvSource({ "MSISDN, +27710101999, MSISDN/+27710101999", "ALIAS, my alias, ALIAS/my%20alias" })
    void aPersonIsFound(String idType, String id, String party) {
        client("{\"id\":7,\"firstname\":\"Ada\",\"middlename\":\"May\",\"lastname\":\"Byron\",\"dateOfBirth\":[1990,1,31]}");

        completes(LOOK_UP, lookUp(idType, id), found(idType, id, "personalInfo", """
                {"dateOfBirth":"1990-01-31","complexName":{"firstName":"Ada","middleName":"May","lastName":"Byron"}}"""));
        assertThat(received()).containsExactly("greenbank GET interop:/interoperation/parties/" + party,
                "greenbank GET interop:/interoperation/accounts/acc-1", "greenbank GET customer:/clients/7");
    }

    @Test
    void aBusinessIsFound() {
        client("{\"id\":7,\"fullname\":\"Byron Ltd\",\"legalForm\":{\"id\":2,\"value\":\"Entity\"}}");

        completes(LOOK_UP, lookUp("MSISDN", PHONE), found("MSISDN", PHONE, "name", "\"Byron Ltd\""));
    }

    @Test
    void thePayersBankIsAskedWhenThePayeesIsNotThisOne() {
        client("{\"id\":7}");
        Map<String, Object> job = new HashMap<>(lookUp("MSISDN", PHONE));
        job.put("payeeTenantId", "otherbank");

        completes(LOOK_UP, job, found("MSISDN", PHONE, "personalInfo", "{\"complexName\":{}}"));
        assertThat(received()).hasSize(3).allMatch(sent -> sent.startsWith("bluebank GET "));
    }

    @Test
    void aLookupWithoutThePayeesBankStopsForAPerson() {
        stopsForAPerson(LOOK_UP, Map.of("partyIdType", "MSISDN", "partyId", PHONE, "tenantId", "greenbank"),
                "Missing job variable payeeTenantId");
    }

    /** Some workflows check partyLookupFailed, which this step doesn't set, so they go on with the payment. */
    @Test
    void today_anUnknownPartySetsNoFailureFlag() {
        String refusal = refusal("error.msg.interop.account.not.found");
        answer("GET", PARTIES, 404, refusal);

        completes(LOOK_UP, lookUp("MSISDN", PHONE),
                refused(refusal, "PayerNotFound", hubError("PayerNotFound", "Payer not found", refusal, "Not possible.")));
        assertThat(received()).hasSize(1);
    }

    @Test
    void today_aLookupAtAnUnknownBankSetsNoFailureFlag() {
        Map<String, Object> job = new HashMap<>(lookUp("MSISDN", PHONE));
        job.putAll(Map.of("tenantId", "nobank", "payeeTenantId", "nobank"));

        completes(LOOK_UP, job, unknownBank());
        assertThat(received()).isEmpty();
    }

    /** The worker takes the bank's name in capitals for its own, and then finds no login for it. */
    @Test
    void today_aBankInCapitalsIsNotFound() {
        Map<String, Object> job = new HashMap<>(lookUp("MSISDN", PHONE));
        job.put("payeeTenantId", "GREENBANK");

        assertThat(completed(LOOK_UP, job)).containsEntry("errorCode", "PayeeFspNotConfigured");
        assertThat(received()).isEmpty();
    }

    @Test
    void today_aFailedLookupHasNoErrorCode() {
        client("{}");
        for (int status : List.of(404, 500)) {
            answer("GET", "/clients/7", status, refusal("error.msg.client.id.invalid"));
            completes(LOOK_UP, lookUp("MSISDN", PHONE), noCode());
        }

        answer("GET", PARTIES, 500, SERVER_ERROR);
        assertThat(completed(LOOK_UP, lookUp("MSISDN", PHONE))).containsEntry("errorCode", null).containsEntry("isErrorHandled", true);
    }

    @ParameterizedTest
    @CsvSource({ "/interoperation/parties/.*, 502", "/interoperation/accounts/acc-1, 404", "/interoperation/accounts/acc-1, 500",
            "/clients/7, 502" })
    void today_aFailedLookupIsNotReported(String path, int status) {
        client("{}");
        answer("GET", path, status, status == 502 ? GATEWAY_ERROR : refusal("error.msg.savingsaccount.id.invalid"));

        assertThat(zeebe.run(LOOK_UP, lookUp("MSISDN", PHONE))).isEqualTo(TOLD_NOTHING);
    }

    @Test
    void today_noAnswerToALookupIsNotReported() {
        assertThat(runWhileFineractIsDown(LOOK_UP, lookUp("MSISDN", PHONE))).isEqualTo(TOLD_NOTHING);
    }

    @Test
    void aRegistrationIsSkippedAsShipped() {
        completes("interop-party-registration-greenbank",
                Map.of("partyIdType", "MSISDN", "partyId", PHONE, "account", "000000012", "tenantId", "greenbank"),
                Map.of("interopRegistrationFailed", false, "accountCurrency", "USD"));
        assertThat(received()).isEmpty();
    }

    @ParameterizedTest
    @CsvSource({ "S000000012, S, 000000012", "L000000012, L, 000000012", "000000012, '', ''" })
    void theAccountNumberSaysWhichKindOfAccountItIs(String identifier, String kind, String number) {
        completes("account-identifier-greenbank", identify(identifier), identified(kind, number));
        assertThat(received()).isEmpty();
    }

    static Map<String, Object> identify(String identifier) {
        return Map.of("transactionId", "tx-1", "tenantId", "bluebank", "accountHoldingInstitutionId", "greenbank", "channelRequest", """
                {"requestDate":"2026-12-24T10:15:30.000Z","amount":"100.10","currency":"USD",
                "payer":[{"partyIdType":"MSISDN","partyIdIdentifier":"%s"}],
                "payee":[{"partyIdType":"accountId","partyIdIdentifier":"%s"}]}""".formatted(PHONE, identifier));
    }

    static Map<String, Object> identified(String kind, String number) {
        return Map.of("accountIdentifier", kind, "accountNumber", number, "externalAccountId", number, "tenantId", "greenbank",
                "payeeTenantId", "greenbank", "transferAction", "CREATE", "requestedDate", "24 December 2026", "channelRequest", """
                        {"amount":{"amount":"100.10","currency":"USD"},
                        "payer":{"partyIdInfo":{"partyIdType":"MSISDN","partyIdentifier":"%s"}},
                        "payee":{"partyIdInfo":{"partyIdType":"ACCOUNT_ID","partyIdentifier":"%s"}}}""".formatted(PHONE, number));
    }

    static Map<String, Object> callback(String query, Object body) {
        return Map.of("X-CallbackURL", callbackUrl() + query, "fineractResponseBody", body);
    }

    @ParameterizedTest
    @CsvSource({ "200, true", "202, true", "302, false", "403, false" })
    void theCallbackIsSentOnce(int status, String successful) {
        answerCallback(status);

        completes(CALLBACK, callback("?id=1", "{\"transferCode\":\"code-1\"}"), Map.of("callbackSuccessful", successful));
        assertThat(received())
                .containsExactly("POST /callback?id=1 text/plain;charset=ISO-8859-1 " + json("{\"transferCode\":\"code-1\"}"));
    }

    @Test
    void aCallbackWithoutAnAddressIsNotSent() {
        completes(CALLBACK, Map.of("fineractResponseBody", "{}"), Map.of("callbackSuccessful", "false"));
        assertThat(received()).isEmpty();
    }

    @Test
    void today_aCallbackThatFailsIsNotTriedAgain() {
        for (int status : List.of(500, 503, 429)) {
            answerCallback(status);
            completes(CALLBACK, callback("", "{}"), Map.of("callbackSuccessful", "false"));
        }
        FINERACT.stubFor(post(urlPathEqualTo("/callback")).willReturn(aResponse().withFault(Fault.EMPTY_RESPONSE)));
        completes(CALLBACK, callback("", "{}"), Map.of("callbackSuccessful", "false"));

        assertThat(received()).hasSize(4);

        assertThat(runWhileFineractIsDown(CALLBACK, callback("", "{}")).completed()).containsEntry("callbackSuccessful", "false");
    }

    /**
     * The address is encoded a second time, a body that isn't a text is no JSON, and letters outside ISO-8859-1 are
     * lost.
     */
    @Test
    void today_aCallbackCanArriveChanged() {
        answerCallback(200);

        completed(CALLBACK, callback("?name=my%20alias", Map.of("name", "Zoë Ж")));

        assertThat(requests().getLast().getUrl()).endsWith("/callback?name=my%2520alias");
        assertThat(requests().getLast().getBodyAsString()).isEqualTo("{name=Zoë ?}");
    }
}
