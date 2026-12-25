package org.mifos.connector.ams.fineract;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.any;
import static com.github.tomakehurst.wiremock.client.WireMock.anyUrl;
import static com.github.tomakehurst.wiremock.client.WireMock.equalTo;
import static com.github.tomakehurst.wiremock.client.WireMock.matching;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.options;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.mifos.connector.common.ams.dto.TransferActionType.CREATE;
import static org.mifos.connector.common.ams.dto.TransferActionType.PREPARE;
import static org.mifos.connector.common.mojaloop.type.TransactionRole.PAYEE;
import static org.mifos.connector.common.mojaloop.type.TransactionRole.PAYER;

import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.http.Fault;
import com.github.tomakehurst.wiremock.stubbing.Scenario;
import com.github.tomakehurst.wiremock.stubbing.ServeEvent;
import com.github.tomakehurst.wiremock.verification.LoggedRequest;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.assertj.core.util.Throwables;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mifos.connector.AmsConnectorApplication;
import org.mifos.connector.ams.properties.AmsLocalProperties;
import org.mifos.connector.ams.properties.MockServiceProperties;
import org.mifos.connector.ams.properties.Tenant;
import org.mifos.connector.ams.properties.TenantProperties;
import org.mifos.connector.ams.tenant.TenantService;
import org.mifos.connector.common.ams.dto.QuoteFspRequestDTO;
import org.mifos.connector.common.ams.dto.TransferFspRequestDTO;
import org.mifos.connector.common.mojaloop.dto.FspMoneyData;
import org.mifos.connector.common.mojaloop.type.AmountType;
import org.mifos.connector.common.mojaloop.type.TransactionRole;
import org.mifos.connector.common.webclient.RestClients;
import org.mifos.connector.common.worker.CannotRetryException;
import org.mifos.connector.common.worker.TransactionFailedException;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClientResponseException;

@ExtendWith(OutputCaptureExtension.class)
class FineractClientTest {

    private static final String BANK = "greenbank";
    private static final String PHONE = "+27710101999";
    private static final FspMoneyData MONEY = new FspMoneyData(new BigDecimal("100.10"), "USD");
    private static final String CONFLICT = code("error.msg.platform.service.query.conflict");
    private static final WireMockServer FINERACT = new WireMockServer(options().dynamicPort());

    static {
        FINERACT.start();
    }

    private final List<Long> pauses = new ArrayList<>();
    private final FineractClient client = client(true);

    @AfterAll
    static void stop() {
        FINERACT.stop();
    }

    @BeforeEach
    void forgetEarlierTests() {
        FINERACT.resetAll();
    }

    private FineractClient client(boolean enabled) {
        // each setting its own host, so that a request to the wrong one shows; one of them ends in a slash
        String host = FINERACT.baseUrl();
        AmsLocalProperties ams = new AmsLocalProperties("1.2", enabled, "", "", false,
                new AmsLocalProperties.Interop(host + "/interop/", "/quotes", "/parties/{idType}/{idValue}", "/transfers",
                        "/accounts/{externalAccountId}"),
                new AmsLocalProperties.Customer(host + "/customer", "/clients/{clientId}", "/clients/{clientId}/images"),
                new AmsLocalProperties.Account("/savingsaccounts", host + "/account", "/api"),
                new AmsLocalProperties.Loan(host + "/loan", "/loans/{accountNumber}/repay"));
        MockServiceProperties stub = new MockServiceProperties(
                new MockServiceProperties.Interop(host + "/stub", "/account/transfers", "/account"),
                new MockServiceProperties.Loan(host + "/stub", "/repay"));
        Tenant bank = new Tenant();
        bank.setName(BANK);
        bank.setAuthtype("basic");
        bank.setUser("user");
        bank.setPassword("made-up");
        TenantProperties banks = new TenantProperties();
        banks.setTenants(List.of(bank));
        return new FineractClient(RestClients.builder().build(), new TenantService(banks), ams, stub,
                new AmsConnectorApplication().objectMapper()) {

            @Override
            protected void pause(long millis) {
                pauses.add(millis);
            }
        };
    }

    private static TransferFspRequestDTO transfer(String code, TransactionRole role) {
        return new TransferFspRequestDTO("tx-1", code, "acc-1", MONEY, role);
    }

    private static String code(String code) {
        return "{\"errors\":[{\"userMessageGlobalisationCode\":\"%s\",\"defaultUserMessage\":\"Account of %s\"}]}".formatted(code, PHONE);
    }

    private static void answer(int status, String body) {
        FINERACT.stubFor(any(anyUrl()).willReturn(aResponse().withStatus(status).withBody(body)));
    }

    /** What Fineract has stored for these keys; under any other key the answer given before counts. */
    private static void answerStored(String keys, int status, String body, boolean stored) {
        FINERACT.stubFor(post(anyUrl()).withHeader("Idempotency-Key", matching(keys))
                .willReturn(aResponse().withStatus(status).withHeader("x-served-from-cache", String.valueOf(stored)).withBody(body)));
    }

    private static List<LoggedRequest> requests() {
        return FINERACT.getAllServeEvents().reversed().stream().map(ServeEvent::getRequest).toList();
    }

    private static List<String> keys() {
        return requests().stream().map(request -> request.getHeader("Idempotency-Key")).toList();
    }

    private static List<String> sent() {
        return requests().stream().map(request -> (request.getMethod() + " " + request.getUrl() + " " + request.getBodyAsString()).trim())
                .toList();
    }

    /** Zeebe tries the step again, and neither the exception nor the log names the customer. */
    private static Throwable triedAgain(ThrowingCallable call, CapturedOutput log) {
        Throwable fault = catchThrowable(call);
        assertThat(fault).isNotNull().isNotInstanceOfAny(TransactionFailedException.class, CannotRetryException.class);
        assertThat(Throwables.getStackTrace(fault) + log).doesNotContain(PHONE.substring(1));
        return fault;
    }

    @Test
    void everyCallSendsWhatWasRecorded() {
        answer(200, "{\"accountId\":\"acc-1\",\"clientId\":7,\"id\":11,\"content\":[]}");

        client.accountId(BANK, "MSISDN", PHONE);
        client.accountId(BANK, "ALIAS", "my alias");
        client.transfer(BANK, PREPARE, transfer("code-1", PAYER));
        client.repayLoan(BANK, "000000012", "{\"transactionAmount\":\"100.10\"}", "tx-1");
        client.accountTransfer(BANK, Map.of("fromClientId", 7), "tx-1", 0);
        client.savingsAccount(BANK, "acc-1");
        client.hasDeposit(BANK, "acc-1", "code-1");
        client.quote(BANK, new QuoteFspRequestDTO("tx-1", null, "quote-1", "acc-1", MONEY, AmountType.SEND, PAYER, null));
        client.account(BANK, "acc-1");
        client.transactions(BANK, "acc-1");
        client.client(BANK, 7);
        client.clientImage(BANK, 7);
        client.savingsAccounts(BANK);
        client.addIdentifier(BANK, "MSISDN", PHONE, "acc-1");
        client.removeIdentifier(BANK, "ALIAS", "my alias");

        assertThat(sent()).containsExactly("GET /interop/parties/MSISDN/+27710101999", "GET /interop/parties/ALIAS/my%20alias",
                "POST /interop/transfers?action=PREPARE {\"transactionCode\":\"tx-1\",\"transferCode\":\"code-1\",\"accountId\":\"acc-1\","
                        + "\"amount\":{\"amount\":100.10,\"currency\":\"USD\"},\"transactionRole\":\"PAYER\"}",
                "POST /loan/loans/000000012/repay {\"transactionAmount\":\"100.10\"}",
                "POST /account/api/accounttransfers {\"fromClientId\":7}", "GET /account/savingsaccounts/external-id/acc-1",
                "GET /account/savingsaccounts/external-id/acc-1",
                "GET /account/savingsaccounts/11/transactions/search?types=1&offset=0&limit=500",
                "POST /interop/quotes {\"transactionCode\":\"tx-1\",\"quoteCode\":\"quote-1\",\"accountId\":\"acc-1\","
                        + "\"amount\":{\"amount\":100.10,\"currency\":\"USD\"},\"amountType\":\"SEND\",\"transactionRole\":\"PAYER\"}",
                "GET /interop/accounts/acc-1", "GET /account/accounts/acc-1/transactions", "GET /customer/clients/7",
                "GET /customer/clients/7/images", "GET /account/savingsaccounts",
                "POST /interop/parties/MSISDN/+27710101999 {\"accountId\":\"acc-1\"}", "DELETE /interop/parties/ALIAS/my%20alias");
        assertThat(requests()).allSatisfy(request -> {
            assertThat(request.getHeader("Fineract-Platform-TenantId")).isEqualTo(BANK);
            assertThat(request.getHeader("Authorization")).isEqualTo("Basic dXNlcjptYWRlLXVw");
            assertThat(request.getHeader("Content-Type")).isEqualTo(request.getBody().length == 0 ? null : "application/json");
        });
        assertThat(keys()).filteredOn(key -> key != null).containsExactly("code-1-PAYER", "tx-1", "tx-1");
    }

    @Test
    void anIdentifierCannotLeadToAnotherAddress() {
        answer(200, "{\"accountId\":\"acc-1\"}");

        client.accountId(BANK, "MSISDN", "a..b/c.?d;e#f%2F");
        for (String identifier : List.of(".", "..", "../../clients/7", "a/./b", "a/..")) {
            assertThat(client.accountId(BANK, "MSISDN", identifier)).isEmpty();
        }

        assertThat(sent()).containsExactly("GET /interop/parties/MSISDN/a..b%2Fc.%3Fd%3Be%23f%252F");
    }

    @Test
    void answersAreReturned() {
        answer(200, "{\"accountId\":\"acc-1\",\"clientId\":7,\"id\":11,\"officeId\":2,\"quoteCode\":\"q\",\"resourceId\":55}");

        assertThat(client.accountId(BANK, "MSISDN", PHONE)).contains("acc-1");
        assertThat(client.account(BANK, "acc-1").getClientId()).isEqualTo("7");
        assertThat(client.client(BANK, 7).getOfficeId()).isEqualTo(2);
        assertThat(client.quote(BANK, new QuoteFspRequestDTO()).getQuoteCode()).isEqualTo("q");
        assertThat(client.accountTransfer(BANK, Map.of(), "tx-1", 0)).isEqualTo(55);
        assertThat(client.transfer(BANK, CREATE, transfer("code-1", PAYEE))).startsWith("{\"accountId\"");
    }

    @Test
    void nobodyHasThisIdentifier() {
        answer(404, code("error.msg.interop.account.not.found"));

        assertThat(client.accountId(BANK, "MSISDN", PHONE)).isEmpty();
    }

    @ParameterizedTest
    @CsvSource({ "404, ''", "404, <html>Not Found</html>", "404, {}", "500, {}", "403, {}", "200, ''", "200, customer27710101999",
            "200, {}", "200, '{\"accountId\":\"\"}'" })
    void anUnclearLookupIsNotNobody(int status, String body, CapturedOutput log) {
        answer(status, body);

        triedAgain(() -> client.accountId(BANK, "MSISDN", PHONE), log);
        triedAgain(() -> client.savingsAccount(BANK, PHONE), log);
        triedAgain(() -> client.hasDeposit(BANK, PHONE, "code-1"), log);
        triedAgain(() -> client.hasWithdrawal(BANK, PHONE, "code-1"), log);
    }

    @ParameterizedTest
    @CsvSource(textBlock = """
            1, code-1, false, true, false
            2, code-1, false, false, true
            1, code-2, false, false, false
            1, code-1, true, false, false
            20, code-1, false, false, false
            """)
    void aPaymentIsFoundByItsCode(int type, String transferCode, boolean reversed, boolean deposit, boolean withdrawal) {
        answer(200, """
                {"id":11,"content":[{"transactionType":{"id":1}},{"transactionType":{"id":%d},"reversed":%s,
                "paymentDetailData":{"receiptNumber":"%s"}}]}""".formatted(type, reversed, transferCode));

        assertThat(client.hasDeposit(BANK, "acc-1", "code-1")).isEqualTo(deposit);
        assertThat(client.hasWithdrawal(BANK, "acc-1", "code-1")).isEqualTo(withdrawal);
    }

    @Test
    void anOlderPaymentIsFoundOnTheNextPage() {
        answer(200, "{\"id\":11,\"content\":[" + "{},".repeat(499) + "{}]}");
        FINERACT.stubFor(any(anyUrl()).withQueryParam("offset", equalTo("1")).willReturn(aResponse()
                .withBody("{\"content\":[{\"transactionType\":{\"id\":1},\"paymentDetailData\":{\"receiptNumber\":\"code-1\"}}]}")));

        assertThat(client.hasDeposit(BANK, "acc-1", "code-1")).isTrue();
    }

    @Test
    void theSearchInAVeryLargeAccountEnds() {
        answer(200, "{\"id\":11,\"content\":[" + "{},".repeat(499) + "{}]}");

        assertThatThrownBy(() -> client.hasDeposit(BANK, "acc-1", "code-1")).isInstanceOf(CannotRetryException.class);
        assertThat(sent()).last().asString().contains("offset=99");
    }

    @ParameterizedTest
    @CsvSource({ "200, {}", "200, '{\"content\":{}}'",
            "404, '{\"userMessageGlobalisationCode\":\"error.msg.saving.account.id.invalid\"}'" })
    void anUnclearSearchIsNotNoPayment(int status, String body, CapturedOutput log) {
        answer(200, "{\"id\":11}");
        FINERACT.stubFor(any(anyUrl()).withQueryParam("offset", equalTo("0")).willReturn(aResponse().withStatus(status).withBody(body)));

        triedAgain(() -> client.hasDeposit(BANK, PHONE, "code-1"), log);
    }

    @Test
    void bothSidesOfOnePaymentHaveTheirOwnKey() {
        answer(200, "{}");

        client.transfer(BANK, CREATE, transfer("code-1", PAYER));
        client.transfer(BANK, CREATE, transfer("code-1", PAYEE));

        assertThat(keys()).containsExactly("code-1-PAYER", "code-1-PAYEE");
    }

    @Test
    void aKeyFitsIntoFineractsColumn() {
        answer(200, "{}");

        String longCode = "c".repeat(44);
        client.transfer(BANK, CREATE, transfer(longCode, PAYER));
        client.transfer(BANK, CREATE, transfer(longCode + "c", PAYER));
        client.transfer(BANK, CREATE, transfer(longCode + "c", PAYER));
        client.transfer(BANK, CREATE, transfer(longCode + "d", PAYER));

        assertThat(keys().get(0)).isEqualTo(longCode + "-PAYER");
        assertThat(keys().get(1)).hasSize(36).isEqualTo(keys().get(2)).isNotEqualTo(keys().get(3));
    }

    @Test
    void aPaymentWithoutAnIdIsNotSent() {
        for (String none : new String[] { null, " " }) {
            assertThatThrownBy(() -> client.transfer(BANK, CREATE, transfer(none, PAYER))).isInstanceOf(CannotRetryException.class);
            assertThatThrownBy(() -> client.repayLoan(BANK, "1", "{}", none)).isInstanceOf(CannotRetryException.class);
        }
        assertThat(requests()).isEmpty();
    }

    @Test
    void afterAConflictTheNextKeyIsUsed() {
        answer(200, "{}");
        answerStored("(code-1-PAYER|tx-1)(#2)?", 409, CONFLICT, false);

        client.transfer(BANK, PREPARE, transfer("code-1", PAYER));
        client.repayLoan(BANK, "000000012", "{}", "tx-1");

        assertThat(keys()).containsExactly("code-1-PAYER", "code-1-PAYER#2", "code-1-PAYER#3", "tx-1", "tx-1#2", "tx-1#3");
        assertThat(pauses).containsExactly(200L, 200L, 200L, 200L);
    }

    @Test
    void aStoredConflictIsLeftBehindOnlyIfItStays() {
        answer(200, "{}");
        answerStored("tx-1(#[2-4])?", 409, CONFLICT, true);

        client.repayLoan(BANK, "000000012", "{}", "tx-1");

        assertThat(keys()).containsExactly("tx-1", "tx-1", "tx-1#2", "tx-1#3", "tx-1#4", "tx-1#5");
        assertThat(pauses).containsExactly(5000L);
    }

    @Test
    void aSuccessThatReplacesAStoredConflictIsTheAnswer() {
        answer(200, "{\"resourceId\":55}");
        FINERACT.stubFor(post(anyUrl()).inScenario("Fineract tries again").whenScenarioStateIs(Scenario.STARTED).willSetStateTo("booked")
                .willReturn(aResponse().withStatus(409).withHeader("x-served-from-cache", "true").withBody(CONFLICT)));

        assertThat(client.accountTransfer(BANK, Map.of(), "tx-1", 0)).isEqualTo(55);

        assertThat(keys()).containsExactly("tx-1", "tx-1");
    }

    @ParameterizedTest
    @CsvSource({ "false, #4", "true, #20" })
    void theLastKeyEndsTheTry(boolean stored, String last, CapturedOutput log) {
        answerStored(".*", 409, CONFLICT, stored);

        triedAgain(() -> client.transfer(BANK, PREPARE, transfer("code-1", PAYER)), log);

        assertThat(keys()).last().isEqualTo("code-1-PAYER" + last);
    }

    @Test
    void aPaymentThatWaitsForApprovalStopsForAPerson() {
        answer(200, "{\"commandId\":5,\"rollbackTransaction\":true}");

        assertThatThrownBy(() -> client.transfer(BANK, PREPARE, transfer("code-1", PAYER))).isInstanceOf(CannotRetryException.class)
                .hasMessageContaining("waits for approval");
        assertThatThrownBy(() -> client.repayLoan(BANK, "000000012", "{}", "tx-1")).isInstanceOf(CannotRetryException.class);
        assertThatThrownBy(() -> client.accountTransfer(BANK, Map.of(), "tx-1", 0)).isInstanceOf(CannotRetryException.class);
    }

    @Test
    void aStoredServerErrorEndsWithATransferOnly(CapturedOutput log) {
        answer(200, "{}");
        answerStored("(code-1-PAYER|tx-1)", 500, code("error.msg.platform.server.side.error"), true);

        client.transfer(BANK, PREPARE, transfer("code-1", PAYER));
        triedAgain(() -> client.repayLoan(BANK, "000000012", "{}", "tx-1"), log);
        triedAgain(() -> client.accountTransfer(BANK, Map.of(), "tx-1", 0), log);

        assertThat(keys()).containsExactly("code-1-PAYER", "code-1-PAYER", "code-1-PAYER#2", "tx-1", "tx-1");
    }

    @Test
    void aStoredRefusalEndsWithATransferOnly() {
        answer(200, "{}");
        answerStored("(code-1-PAYER|tx-1)", 403, code("error.msg.savingsaccount.transaction.insufficient.account.balance"), true);

        client.transfer(BANK, CREATE, transfer("code-1", PAYER));
        assertThatThrownBy(() -> client.repayLoan(BANK, "000000012", "{}", "tx-1")).isInstanceOf(FineractRefusedException.class);
        assertThatThrownBy(() -> client.accountTransfer(BANK, Map.of(), "tx-1", 0)).isInstanceOf(FineractRefusedException.class);

        assertThat(keys()).containsExactly("code-1-PAYER", "code-1-PAYER", "code-1-PAYER#2", "tx-1", "tx-1");
    }

    /** Under the next key Fineract could say "too little money", although the money is held. */
    @Test
    void aStoredAlreadyIsTheAnswer() {
        answerStored(".*", 403, code("error.msg.interop.transfer.already.committed"), true);

        assertThatThrownBy(() -> client.transfer(BANK, PREPARE, transfer("code-1", PAYER))).isInstanceOf(FineractRefusedException.class);

        assertThat(keys()).containsExactly("code-1-PAYER");
    }

    /** 425: Fineract is still at work on this key, and sends our own request back. */
    @ParameterizedTest
    @CsvSource({ "425, true", "500, false", "503, false", "429, false", "401, false", "302, false" })
    void anUnclearAnswerIsLeftToTheNextTry(int status, boolean stored, CapturedOutput log) {
        answerStored(".*", status, "{\"accountId\":\"" + PHONE + "\"}", stored);

        Throwable fault = triedAgain(() -> client.transfer(BANK, CREATE, transfer("code-1", PAYER)), log);

        assertThat(((RestClientResponseException) fault).getStatusCode().value()).isEqualTo(status);
        assertThat(keys()).containsExactly("code-1-PAYER");
    }

    @Test
    void aLostAnswerIsLeftToTheNextTry(CapturedOutput log) {
        FINERACT.stubFor(any(anyUrl()).willReturn(aResponse().withFault(Fault.EMPTY_RESPONSE)));

        assertThat(triedAgain(() -> client.repayLoan(BANK, PHONE, "{}", "tx-1"), log)).isInstanceOf(ResourceAccessException.class);

        assertThat(keys()).containsExactly("tx-1");
        assertThat(log).contains("No answer from Fineract to POST " + FINERACT.baseUrl() + "/loan/loans/{accountNumber}/repay");
    }

    @Test
    void aRefusalNamesItsCodeButNotTheCustomer(CapturedOutput log) {
        String code = "error.msg.savingsaccount.transaction.insufficient.account.balance";
        answer(403, code(code));

        Throwable refusal = catchThrowable(() -> client.transfer(BANK, CREATE, transfer("code-1", PAYER)));

        assertThat(refusal).isInstanceOf(FineractRefusedException.class).hasMessageContaining(code);
        assertThat(((FineractRefusedException) refusal).error().message()).contains(PHONE);
        assertThat(Throwables.getStackTrace(refusal) + log).doesNotContain(PHONE);
        assertThat(requests()).hasSize(1);
    }

    @Test
    void withoutFineractTheStubIsAsked() {
        answer(200, "{\"accountId\":\"acc-1\"}");
        FineractClient stubbed = client(false);

        stubbed.accountId(BANK, "MSISDN", PHONE);
        stubbed.transfer(BANK, CREATE, transfer("code-1", PAYEE));
        stubbed.repayLoan(BANK, "000000012", "{}", "tx-1");

        assertThat(requests()).extracting(LoggedRequest::getUrl).containsExactly("/stub/account", "/stub/account/transfers?action=CREATE",
                "/stub/repay");
    }
}
