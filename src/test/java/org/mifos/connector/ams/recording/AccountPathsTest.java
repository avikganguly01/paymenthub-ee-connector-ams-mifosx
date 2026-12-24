package org.mifos.connector.ams.recording;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;

class AccountPathsTest extends FineractRecording {

    private static final HttpClient CLIENT = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build();
    private static final Map<String, String> GREENBANK = Map.of("Platform-TenantId", "greenbank");
    private static final String BY_PHONE = "/ams/accounts/MSISDN/" + PHONE + "/";
    private static final String LOOKUP = "greenbank GET interop:/interoperation/parties/";
    private static final String ACCOUNT = "/interoperation/accounts/acc-1";
    private static final String READ = "greenbank GET interop:" + ACCOUNT;

    /** The paths that read an account. */
    enum Path {

        status("""
                {"accountStatus":"savingsAccountStatusType.active","subStatus":"SavingsAccountSubStatusEnum.none","lei":""}"""), //
        accountname("""
                {"name":{"title":"","firstName":"Ada","middleName":"May","lastName":"Byron","fullName":"Ada May Byron",
                "nativeName":"Ada Byron"},"lei":"","image":"data:image/png;base64,AAAA"}"""), //
        balance("""
                {"accountStatus":"savingsAccountStatusType.active","currentBalance":"1000.50","availableBalance":"900.10",
                "reservedBalance":"","unclearedBalance":"","currency":"USD"}"""), //
        transactions("[{\"id\":\"1\",\"amount\":10.50}]");

        final String answer;

        Path(String answer) {
            this.answer = answer;
        }

        /** What Fineract is asked. */
        List<String> received(String party) {
            String lookup = LOOKUP + party;
            return switch (this) {
                case status, balance -> List.of(lookup, READ);
                case accountname -> List.of(lookup, READ, "greenbank GET customer:/clients/7/images", "greenbank GET customer:/clients/7");
                case transactions -> List.of(lookup, "greenbank GET account:" + ACCOUNT + "/transactions");
            };
        }
    }

    private static void account() {
        account("ACTIVE", "USD", "900.10");
    }

    private static void account(String status, String currency, String available) {
        answer("acc-1");
        answer("GET", ACCOUNT, 200, """
                {"accountId":"acc-1","clientId":7,"currency":"%s","accountBalance":1000.50,"availableBalance":%s,
                "status":"%s","subStatus":"NONE"}""".formatted(currency, available, status));
        answer("GET", ACCOUNT + "/transactions", 200, Path.transactions.answer);
        answer("GET", "/clients/7", 200, """
                {"id":7,"firstname":"Ada","middlename":"May","lastname":"Byron","fullname":"Ada May Byron","displayName":"Ada Byron"}""");
        answer("GET", "/clients/7/images", 200, "data:image/png;base64,AAAA");
    }

    /** Status, content type and body; an answer without a body has no content type worth comparing. */
    private String get(String path, Map<String, String> headers) {
        return describe(send("GET", path, headers, ""));
    }

    private static String describe(HttpResponse<String> response) {
        String body = response.body();
        return response.statusCode()
                + (body.isEmpty() ? "" : " " + response.headers().firstValue("Content-Type").orElse(null) + " " + json(body));
    }

    private HttpResponse<String> send(String method, String path, Map<String, String> headers, String body) {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create(connector + path)).method(method,
                HttpRequest.BodyPublishers.ofString(body));
        headers.forEach(request::header);
        try {
            return CLIENT.send(request.build(), HttpResponse.BodyHandlers.ofString());
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static String error(int status, String description) {
        return status + " application/json " + json(Map.of("errorCode", status, "errorDescription", description));
    }

    @Test
    void theRootAnswersWithoutABody() {
        assertThat(get("/", Map.of())).isEqualTo("200");
    }

    @ParameterizedTest
    @EnumSource
    void anAccountIsRead(Path path) {
        account();

        assertThat(get(BY_PHONE + path, GREENBANK)).isEqualTo("200 application/json " + json(path.answer));
        assertThat(received()).isEqualTo(path.received("MSISDN/" + PHONE));
    }

    @ParameterizedTest
    @EnumSource
    void theIdentifierIsDecodedAndEncodedAgain(Path path) {
        account();
        get("/ams/accounts/ALIAS/my%20alias/" + path, GREENBANK);
        assertThat(received()).isEqualTo(path.received("ALIAS/my%20alias"));

        FINERACT.resetRequests();
        get("/ams/accounts/MSISDN/%2B27710101999/" + path, GREENBANK);
        assertThat(received()).isEqualTo(path.received("MSISDN/" + PHONE));
    }

    @ParameterizedTest
    @EnumSource
    void anUnknownAccountIsNotFound(Path path) {
        answer("GET", PARTIES, 404, refusal("error.msg.interop.account.not.found"));

        assertThat(get(BY_PHONE + path, GREENBANK)).isEqualTo(error(404, "No account for MSISDN " + PHONE));
        assertThat(received()).containsExactly(LOOKUP + "MSISDN/" + PHONE);
    }

    @ParameterizedTest
    @EnumSource
    void anUnknownTenantIsRefused(Path path) {
        assertThat(get(BY_PHONE + path, Map.of("Platform-TenantId", "nobank"))).isEqualTo(error(400, "Unknown tenant nobank"));
        assertThat(get(BY_PHONE + path, Map.of())).isEqualTo(error(400, "Unknown tenant null"));
        assertThat(received()).isEmpty();
    }

    @ParameterizedTest
    @EnumSource
    void aServerErrorInTheLookupIsNotAnUnknownAccount(Path path) {
        answer("GET", PARTIES, 500, SERVER_ERROR);

        assertThat(get(BY_PHONE + path, GREENBANK)).isEqualTo(error(500, "The account management system could not be reached"));
    }

    @Test
    void anErrorInTheTransactionsIsPassedOn() {
        account();
        answer("GET", ACCOUNT + "/transactions", 500, SERVER_ERROR);

        assertThat(get(BY_PHONE + "transactions", GREENBANK)).isEqualTo("500 application/json " + json(SERVER_ERROR));
    }

    @Test
    void theStatusIsUnavailableWhileFineractIsDown() {
        assertThat(whileFineractIsDown(() -> get(BY_PHONE + "status", GREENBANK)))
                .isEqualTo(error(503, "The account management system could not be reached"));
    }

    @Test
    void statementEntriesAreAlwaysEmpty() {
        for (Map<String, String> headers : List.of(GREENBANK, Map.of("Platform-TenantId", "nobank"), Map.<String, String>of())) {
            assertThat(get(BY_PHONE + "statemententries", headers)).isEqualTo("204");
        }
        assertThat(received()).isEmpty();
    }

    @ParameterizedTest
    @EnumSource(mode = EnumSource.Mode.EXCLUDE, names = "status")
    void today_theOtherPathsBlameTheCallerWhileFineractIsDown(Path path) {
        assertThat(whileFineractIsDown(() -> get(BY_PHONE + path, GREENBANK))).isEqualTo("400");
    }

    @ParameterizedTest
    @CsvSource({ "status, /interoperation/parties/.*, 502", "status, /interoperation/accounts/acc-1, 500",
            "accountname, /interoperation/accounts/acc-1, 500", "accountname, /clients/7, 500",
            "balance, /interoperation/accounts/acc-1, 500" })
    void aServerErrorIsPassedOnWithoutItsText(Path path, String failing, int status) {
        account();
        answer("GET", failing, status, status == 502 ? GATEWAY_ERROR : SERVER_ERROR);

        assertThat(get(BY_PHONE + path, GREENBANK)).isEqualTo(String.valueOf(status));
    }

    /** The account is looked up, but then reading it gets no answer, or the account is gone. */
    @ParameterizedTest
    @EnumSource
    void anAccountThatCannotBeReadIsAnsweredWithoutABody(Path path) {
        account();
        loseAnswer("GET", ACCOUNT + ".*");
        assertThat(get(BY_PHONE + path, GREENBANK)).isEqualTo("500");

        if (path != Path.transactions) {
            answer("GET", ACCOUNT, 404, refusal("error.msg.interop.account.not.found"));
            assertThat(get(BY_PHONE + path, GREENBANK)).isEqualTo("404");
        }
    }

    @Test
    void today_aCustomerWithoutAnImageHasFineractsErrorAsImage() {
        account();
        String refusal = refusal("error.msg.entity.image.not.found");
        answer("GET", "/clients/7/images", 404, refusal);

        assertThat(get(BY_PHONE + "accountname", GREENBANK)).isEqualTo(
                "200 application/json " + json(Path.accountname.answer.replace("\"data:image/png;base64,AAAA\"", text(refusal))));
    }

    private static final String BATCH = "{\"payerIdentifier\":\"" + PHONE + "\",\"currency\":\"USD\",\"amount\":\"900.10\"}";

    private static Map<String, String> batchHeaders() {
        return new HashMap<>(Map.of("X-Client-Correlation-ID", "c-1", "X-CallbackURL", callbackUrl(), "Platform-TenantId", "greenbank",
                "Content-Type", "application/json"));
    }

    private String authorize(String query, Map<String, String> headers, String body) {
        return describe(send("POST", "/batches/b-1" + query, headers, body));
    }

    /** The batch is accepted, and then the callback has this answer. */
    private void assertAnswered(Map<String, String> headers, String body, String answer) {
        answerCallback(200);

        assertThat(authorize("?command=authorize", headers, body)).isEqualTo("202");
        await().untilAsserted(
                () -> assertThat(received()).isNotEmpty().last().isEqualTo("POST /callback application/json " + json(answer)));
    }

    @Test
    void aBatchThePayerCanPayIsAuthorized() {
        account();

        assertAnswered(batchHeaders(), BATCH, "{\"clientCorrelationId\":\"c-1\",\"status\":\"Y\"}");
        assertThat(received()).hasSize(3).startsWith(LOOKUP + "MSISDN/" + PHONE, READ);
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', textBlock = """
            ACTIVE | USD | 900.09 | Insufficient funds in the payer's account
            CLOSED | USD | 900.10 | The payer's account isn't active
            ACTIVE | KES | 900.10 | The payer's account is in KES, not USD
            """)
    void aBatchThePayerCannotPayIsNotAuthorized(String status, String currency, String available, String reason) {
        account(status, currency, available);

        assertAnswered(batchHeaders(),
                "{\"payerIdentifierType\":\"ALIAS\",\"payerIdentifier\":\"my alias\",\"currency\":\"USD\",\"amount\":900.10}", no(reason));
        assertThat(received()).startsWith(LOOKUP + "ALIAS/my%20alias");
    }

    @ParameterizedTest
    @ValueSource(strings = { "greenbank", "nobank" })
    void aBatchOfAnUnknownPayerOrBankIsNotAuthorized(String bank) {
        answer("GET", PARTIES, 404, refusal("error.msg.interop.account.not.found"));
        Map<String, String> headers = batchHeaders();
        headers.put("Platform-TenantId", bank);

        assertAnswered(headers, BATCH, no("The payer has no account at this bank"));
    }

    @Test
    void aBatchThatCannotBeCheckedIsNotAuthorized() {
        account();
        answer("GET", ACCOUNT, 500, SERVER_ERROR);
        assertAnswered(batchHeaders(), BATCH, no("The payer's bank couldn't check the payer's account"));

        FINERACT.resetRequests();
        loseAnswer("GET", ACCOUNT);
        assertAnswered(batchHeaders(), BATCH, no("The payer's bank couldn't check the payer's account"));
    }

    @Test
    void aBatchWhoseLookupFailsIsNotAuthorized() {
        loseAnswer("GET", PARTIES);
        assertAnswered(batchHeaders(), BATCH, no("The payer's bank couldn't check the payer's account"));

        FINERACT.resetRequests();
        answer("GET", PARTIES, 500, SERVER_ERROR);
        assertAnswered(batchHeaders(), BATCH, no("The payer's bank couldn't check the payer's account"));
    }

    private static String no(String reason) {
        return "{\"clientCorrelationId\":\"c-1\",\"status\":\"N\",\"reason\":\"" + reason + "\"}";
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', textBlock = """
            {"currency":"USD","amount":"1"}                                 | payerIdentifier, currency and amount are required
            {"payerIdentifier":"7","amount":"1"}                            | payerIdentifier, currency and amount are required
            {"payerIdentifier":"7","currency":"USD"}                        | payerIdentifier, currency and amount are required
            {"payerIdentifier":"7","currency":"USD","amount":"-0.01"}       | amount must be a non-negative decimal
            {"payerIdentifier":"7","currency":"USD","amount":"a lot"}       | amount must be a non-negative decimal
            [1]                                                             | the body must be a JSON object
            <xml/>                                                          | the body must be a JSON object
            """)
    void aBatchWithoutAUsableBodyIsRefused(String body, String error) {
        assertThat(authorize("?command=authorize", batchHeaders(), body)).isEqualTo(batchError(error));
        assertThat(received()).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = { "", "?command=pay" })
    void anotherCommandIsRefused(String query) {
        assertThat(authorize(query, batchHeaders(), BATCH)).isEqualTo(batchError("command must be authorize"));
    }

    @ParameterizedTest
    @ValueSource(strings = { "X-Client-Correlation-ID", "X-CallbackURL", "Platform-TenantId" })
    void aBatchWithoutAHeaderIsRefused(String header) {
        Map<String, String> headers = batchHeaders();
        headers.remove(header);

        assertThat(authorize("?command=authorize", headers, BATCH)).isEqualTo(batchError(header + " is required"));
        assertThat(received()).isEmpty();
    }

    @Test
    void theOtherSpellingOfTheCallbackHeaderIsAccepted() {
        Map<String, String> headers = batchHeaders();
        headers.put("X-Callback-URL", headers.remove("X-CallbackURL"));

        assertThat(authorize("?command=authorize", headers, BATCH)).isEqualTo("202");
        await().untilAsserted(() -> assertThat(received()).anyMatch(sent -> sent.startsWith("POST /callback")));
    }

    private static String batchError(String error) {
        return "400 application/json " + json(Map.of("error", error));
    }
}
