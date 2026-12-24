package org.mifos.connector.ams.recording;

import static org.assertj.core.api.Assertions.assertThat;

import com.github.tomakehurst.wiremock.verification.LoggedRequest;
import java.math.BigDecimal;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mifos.connector.common.worker.WorkerHarness.Outcome;

class MoneyStepsTest extends FineractRecording {

    private static final String TRANSFERS = "/interoperation/transfers";
    private static final String REPAYMENT = "/interoperation/transactions/000000012/loanrepayment";
    private static final String BOTH = "(" + TRANSFERS + "|" + REPAYMENT + ")";
    private static final String ANSWER = "{\"transactionCode\":\"tx-1\",\"transferCode\":\"code-from-fineract\",\"state\":\"ACCEPTED\"}";

    enum Step {

        HOLD("block-funds", "PREPARE", "transferPrepareFailed", "PAYER", null), //
        HOLD_API("block-funds", "PREPARE", "transferPrepareFailed", "PAYER", null), //
        BOOK("book-funds", "CREATE", "transferCreateFailed", "PAYER", "code-1"), //
        RELEASE("release-block", "RELEASE", "transferReleaseFailed", "PAYEE", "code-1"), //
        COMMIT("payee-commit-transfer-greenbank", "CREATE", "transferCreateFailed", "PAYEE", "switch-1"), //
        DEPOSIT("payee-deposit-transfer-greenbank", "CREATE", "transferCreateFailed", "PAYEE", null), //
        LOAN("payee-loan-transfer-greenbank", "CREATE", "transferCreateFailed", null, null);

        final String jobType;
        final String action;
        final String failureFlag;
        final String role;
        /** Null if the connector makes one up; see {@link #today_aHoldAndADepositGetANewCodeOnEachTry}. */
        final String code;

        Step(String jobType, String action, String failureFlag, String role, String code) {
            this.jobType = jobType;
            this.action = action;
            this.failureFlag = failureFlag;
            this.role = role;
            this.code = code;
        }

        /** These two get other variables than the rest. */
        boolean api() {
            return this == HOLD_API || this == BOOK;
        }

        Map<String, Object> job(String idType, String id) {
            String other = party("MSISDN", "0711000000");
            boolean paysOut = this == COMMIT || this == DEPOSIT || this == LOAN;
            String parties = "\"payer\":%s,\"payee\":%s,".formatted(paysOut ? other : party(idType, id),
                    paysOut ? party(idType, id) : other);
            String request = "{" + parties + "\"amount\":{\"amount\":\"100.10\",\"currency\":\"USD\"}}";
            Map<String, Object> job = new HashMap<>(Map.of("transactionId", "tx-1", "bookTransactionId", "book-1", "transferCode", "code-1",
                    "tenantId", "greenbank", "payeeTenantId", "bluebank", "accountHoldingInstitutionId", "bluebank", "accountNumber",
                    "000000012", "requestedDate", "24 December 2026", "amount", money("100.10")));
            job.putAll(Map.of("initiator", "PAYER", "initiatorType", "BUSINESS", "scenario", "TRANSFER", "note", "rent"));
            job.put(this == COMMIT ? "quoteSwitchRequest" : "channelRequest", request);
            job.put("switchTransferRequest", "{\"transferId\":\"switch-1\"}");
            if (this != HOLD) {
                job.put("processType", "api");
            }
            return job;
        }

        private static String party(String idType, String id) {
            return "{\"partyIdInfo\":{\"partyIdType\":\"%s\",\"partyIdentifier\":\"%s\"}}".formatted(idType, id);
        }

        /** The request that moves the money. {@code account} and {@code extra} are pieces of JSON. */
        String request(String code, String account, String amount, String extra) {
            if (this == LOAN) {
                return "bluebank POST ~" + REPAYMENT + " application/json " + json("""
                        {"transactionDate":"24 December 2026","transactionAmount":"%s","locale":"en","dateFormat":"dd MMMM yyyy"}"""
                        .formatted(amount));
            }
            return "greenbank POST ~" + TRANSFERS + "?action=" + action + " application/json " + json("""
                    {"transactionCode":"%s","transferCode":"%s",%s"amount":{"amount":%s,"currency":"USD"},"transactionRole":"%s"%s}"""
                    .formatted(this == COMMIT ? "book-1" : "tx-1", code, account, amount, role, extra));
        }

        String request(String code) {
            // the deposit and the loan read the text in channelRequest, the others a number, which has no trailing zero
            return request(code, "\"accountId\":\"acc-1\",", this == DEPOSIT || this == LOAN ? "100.10" : "100.1", "");
        }

        Map<String, Object> done(String code, String answer, String codeInAnswer) {
            if (api()) {
                return Map.of("transferPrepareFailed", false, "transferCreateFailed", false, "transferCode", codeInAnswer,
                        "fineractResponseBody", answer);
            }
            Map<String, Object> added = new HashMap<>(
                    Map.of("transferCreateFailed", false, "transferResponse-" + action, answer, "fineractResponseBody", answer));
            added.put(failureFlag, false);
            if (this == HOLD) {
                added.put("transferCode", code);
            }
            return added;
        }
    }

    private static Map<String, Object> money(String amount) {
        return Map.of("amount", new BigDecimal(amount), "currency", "USD");
    }

    private static String lookup(String party) {
        return "greenbank GET ~/interoperation/parties/" + party;
    }

    /** The transfer code in the last request. */
    static String codeSent() {
        return requests().getLast().getBodyAsString().replaceAll(".*\"transferCode\":\"([^\"]*)\".*", "$1");
    }

    private static String code(Step step) {
        return step.code != null ? step.code : codeSent();
    }

    private Outcome run(Step step) {
        return zeebe.run(step.jobType, step.job("MSISDN", PHONE));
    }

    private Map<String, Object> completed(Step step) {
        return completed(step.jobType, step.job("MSISDN", PHONE));
    }

    private static List<String> keysSent() {
        return requests().stream().map(request -> request.getHeader("Idempotency-Key")).toList();
    }

    @ParameterizedTest
    @EnumSource
    void theMoneyMovesOnce(Step step) {
        answer("acc-1");
        answer("POST", BOTH, 200, ANSWER);

        Map<String, Object> job = step.job("MSISDN", PHONE);
        Map<String, Object> completed = completed(step.jobType, job);

        String code = code(step);
        assertVariables(job, completed, step.done(code, ANSWER, "code-from-fineract"));
        assertThat(received())
                .isEqualTo(step == Step.LOAN ? List.of(step.request(code)) : List.of(lookup("MSISDN/" + PHONE), step.request(code)));
        if (step != Step.LOAN) {
            assertThat(keysSent()).containsOnlyNulls();
        }
    }

    @ParameterizedTest
    @EnumSource(mode = EnumSource.Mode.EXCLUDE, names = "LOAN")
    void anAliasWithASpaceIsLookedUpAsItIs(Step step) {
        answer("acc-1");
        answer("POST", BOTH, 200, ANSWER);

        completed(step.jobType, step.job("ALIAS", "my alias"));

        assertThat(received()).isEqualTo(List.of(lookup("ALIAS/my%20alias"), step.request(code(step))));
    }

    @ParameterizedTest
    @CsvSource(textBlock = """
            error.msg.interop.account.not.found,                                               PayerNotFound,            Payer not found
            validation.msg.interoperation.transfer.accountId.cannot.be.blank,                  PayerNotFound,            Payer not found
            error.msg.savingsaccount.transaction.insufficient.account.balance.withdraw,        PayerInsufficientBalance, Payer Party Insufficient Balance
            error.msg.savingsaccount.transaction.insufficient.account.balance,                 PayerInsufficientBalance, Payer Party Insufficient Balance
            validation.msg.savingsaccount.transaction.transactionAmount.not.greater.than.zero, ExtValidationError,       Generic validation error
            validation.msg.invalid.decimal.format,                                             ExtValidationError,       Generic validation error
            error.msg.currency.currencyCode.invalid,                                           PayeeCurrencyInvalid,     Payee currency invalid
            error.msg.currency.currencyCode.invalid.or.not.supported,                          PayeeCurrencyInvalid,     Payee currency invalid
            error.msg.currency.currencyCode.inUse,                                             PayeeCurrencyInvalid,     Payee currency invalid
            """)
    void aRefusalIsTranslated(String fineractsCode, String errorCode, String description) {
        for (Step step : Step.values()) {
            assertRefused(step, 403, refusal(fineractsCode), errorCode,
                    hubError(errorCode, description, refusal(fineractsCode), "Not possible."));
        }
    }

    @ParameterizedTest
    @EnumSource
    void anUnknownRefusalKeepsFineractsCodeAndText(Step step) {
        assertRefused(step, 400, refusal("error.msg.something.else"), "error.msg.something.else", "Not possible.");
    }

    @ParameterizedTest
    @EnumSource
    void aRefusalWithoutDetailsIsTranslatedByItsOwnCode(Step step) {
        String refusal = """
                {"developerMessage":"d","httpStatusCode":"404","defaultUserMessage":"No such account.",
                "userMessageGlobalisationCode":"error.msg.interop.account.not.found","errors":[]}""";

        assertRefused(step, 404, refusal, "PayerNotFound", hubError("PayerNotFound", "Payer not found", refusal, "No such account."));
    }

    /** Only a repeated CREATE is a success; a repeated hold or release is refused. */
    @ParameterizedTest
    @ValueSource(strings = { "error.msg.interop.transfer.already.committed", "error.msg.interop.transfer.already.on.hold" })
    void aRepeatedPostingIsDoneAndAnyOtherRepeatIsRefused(String code) {
        for (Step step : Step.values()) {
            if (step == Step.BOOK || step == Step.COMMIT || step == Step.DEPOSIT) {
                FINERACT.resetRequests();
                answer("acc-1");
                answer("POST", BOTH, 403, refusal(code));
                Map<String, Object> job = step.job("MSISDN", PHONE);
                Map<String, Object> completed = completed(step.jobType, job);
                String sent = codeSent();
                String done = "{\"transferCode\":\"%s\",\"alreadyPosted\":true}".formatted(sent);
                assertVariables(job, completed, step.done(sent, done, sent));
                assertThat(received()).containsExactly(lookup("MSISDN/" + PHONE), step.request(sent));
            } else {
                assertRefused(step, 403, refusal(code), code, "Not possible.");
            }
        }
    }

    /**
     * Today the transfer is sent all the same, and its refusal is the one reported. That is to change, so only the code
     * is compared.
     */
    @ParameterizedTest
    @EnumSource(mode = EnumSource.Mode.EXCLUDE, names = "LOAN")
    void anUnknownAccountIsRefused(Step step) {
        answer("GET", "/interoperation/parties/.*", 404, refusal("error.msg.interop.account.not.found"));
        answer("POST", TRANSFERS, 400, refusal("validation.msg.interoperation.transfer.accountId.cannot.be.blank"));

        Map<String, Object> completed = completed(step);

        assertThat(completed).containsEntry("errorCode", "PayerNotFound");
        if (!step.api()) { // see today_aRefusedHoldOrBookingSetsNoFailureFlag
            assertThat(completed).containsEntry(step.failureFlag, true);
        }
    }

    @ParameterizedTest
    @EnumSource
    void aConflictIsTriedAgainThreeTimes(Step step) {
        answer("acc-1");
        answer("POST", BOTH, 200, ANSWER);
        answerConflictFirst(3, BOTH);
        Map<String, Object> job = step.job("MSISDN", PHONE);

        Map<String, Object> completed = completed(step.jobType, job);

        String code = code(step);
        assertVariables(job, completed, step.done(code, ANSWER, "code-from-fineract"));
        String request = step.request(code);
        List<String> four = List.of(request, request, request, request);
        assertThat(received()).filteredOn(sent -> sent.contains(" POST ")).isEqualTo(four);
        assertThat(received()).hasSize(step == Step.LOAN ? 4 : 5);
        // it waits at least 200, 400 and 600 ms; the clock may be a little off
        List<LoggedRequest> requests = requests();
        assertThat(Duration.between(requests.get(requests.size() - 4).getLoggedDate().toInstant(),
                requests.getLast().getLoggedDate().toInstant())).isGreaterThan(Duration.ofMillis(1190));
    }

    @Test
    void anotherConflictIsNotTriedAgain() {
        assertRefused(Step.BOOK, 409, refusal("error.msg.something.else"), "error.msg.something.else", "Not possible.");
    }

    @ParameterizedTest
    @EnumSource
    void aTransferWhoseAnswerIsLostIsSentOnce(Step step) {
        answer("acc-1");
        loseAnswer("POST", BOTH);

        run(step);

        assertThat(received()).filteredOn(sent -> sent.contains(" POST ")).hasSize(1);
    }

    @ParameterizedTest
    @EnumSource(mode = EnumSource.Mode.EXCLUDE, names = "LOAN")
    void feesAreSentWithTheTransactionTypeAndTheNote(Step step) {
        answer("acc-1");
        answer("POST", TRANSFERS, 200, ANSWER);
        Map<String, Object> job = step.job("MSISDN", PHONE);
        job.put("fspFee", money("1.5"));

        completed(step.jobType, job);
        String type = step == Step.DEPOSIT ? "\"initiator\":\"PAYEE\",\"initiatorType\":\"CONSUMER\",\"scenario\":\"DEPOSIT\""
                : "\"initiator\":\"PAYER\",\"initiatorType\":\"BUSINESS\",\"scenario\":\"TRANSFER\"";
        String withFee = ",\"fspFee\":{\"amount\":1.5,\"currency\":\"USD\"},\"transactionType\":{" + type + "},\"note\":\"rent\"";
        assertThat(received().getLast()).isEqualTo(requestWith(step, withFee));

        job.put("fspCommission", money("0.25"));
        completed(step.jobType, job);
        assertThat(received().getLast())
                .isEqualTo(requestWith(step, withFee + ",\"fspCommission\":{\"amount\":0.25,\"currency\":\"USD\"}"));
    }

    private static String requestWith(Step step, String extra) {
        return step.request(code(step), "\"accountId\":\"acc-1\",", step == Step.DEPOSIT ? "100.10" : "100.1", extra);
    }

    @ParameterizedTest
    @CsvSource({ "0.30, 0.3", "1000000.00, 1000000.0", "7, 7" })
    void amountsAreSentInFull(String amount, String asNumber) {
        answer("acc-1");
        answer("POST", BOTH, 200, ANSWER);
        for (Step step : Step.values()) {
            Map<String, Object> job = step.job("MSISDN", PHONE);
            job.put("amount", money(amount));
            job.computeIfPresent("channelRequest", (name, request) -> ((String) request).replace("100.10", amount));

            completed(step.jobType, job);

            assertThat(received().getLast()).isEqualTo(step.request(code(step), "\"accountId\":\"acc-1\",",
                    step == Step.DEPOSIT || step == Step.LOAN ? amount : asNumber, ""));
        }
    }

    /** Without a switch the credit's code is the transaction ID. */
    @Test
    void aCreditWithoutASwitchTransferUsesTheTransactionId() {
        answer("acc-1");
        answer("POST", TRANSFERS, 200, ANSWER);
        Map<String, Object> job = Step.COMMIT.job("MSISDN", PHONE);
        job.keySet().removeAll(List.of("switchTransferRequest", "bookTransactionId"));

        completes(Step.COMMIT.jobType, job, Step.COMMIT.done("tx-1", ANSWER, null));

        assertThat(received().getLast())
                .isEqualTo(Step.COMMIT.request("tx-1").replace("\"transactionCode\" : \"book-1\"", "\"transactionCode\" : \"tx-1\""));
    }

    @ParameterizedTest
    @ValueSource(strings = { "{}", "not JSON" })
    void aCreditWithoutACodeStopsForAPerson(String switchTransferRequest) {
        Map<String, Object> job = Step.COMMIT.job("MSISDN", PHONE);
        job.put("switchTransferRequest", switchTransferRequest);

        assertThat(zeebe.run(Step.COMMIT.jobType, job)).isEqualTo(new Outcome(null, 0, Duration.ZERO,
                "No transfer code: switchTransferRequest has no transferId, or transactionId is missing"));
        assertThat(received()).isEmpty();
    }

    // What later pull requests change on purpose, and what looks like a bug

    @ParameterizedTest
    @EnumSource(names = { "HOLD", "HOLD_API", "DEPOSIT" })
    void today_aHoldAndADepositGetANewCodeOnEachTry(Step step) {
        answer("acc-1");
        answer("POST", TRANSFERS, 200, ANSWER);

        completed(step);
        String first = codeSent();
        completed(step);

        assertThat(List.of(first, codeSent())).doesNotHaveDuplicates()
                .allMatch(code -> code.matches("[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}"));
    }

    @Test
    void today_aLoanRepaymentHasNoIdempotencyKey() {
        answer("POST", REPAYMENT, 200, ANSWER);

        completed(Step.LOAN);

        assertThat(keysSent()).containsOnlyNulls();
    }

    /** The workflow then takes its default path, as if the money had moved. */
    @ParameterizedTest
    @EnumSource(names = { "HOLD_API", "BOOK" })
    void today_aRefusedHoldOrBookingSetsNoFailureFlag(Step step) {
        answer("acc-1");
        answer("POST", TRANSFERS, 403, refusal("error.msg.something.else"));

        completes(step.jobType, step.job("MSISDN", PHONE), Map.of("errorCode", "error.msg.something.else", "errorInformation",
                "Not possible.", "errorPayload", parsed(refusal("error.msg.something.else")), "isErrorHandled", true,
                "fineractResponseBody",
                "ErrorResponse(developerMessage=The request was refused., httpStatusCode=403, defaultUserMessage=Refused., "
                        + "userMessageGlobalisationCode=validation.msg.domain.rule.violation, errors=[FineractError("
                        + "developerMessage=Not possible: 7, defaultUserMessage=Not possible., "
                        + "userMessageGlobalisationCode=error.msg.something.else, parameterName=id, value=7, args=[Args(value=7)])])"));
    }

    /** Here too the workflow takes its default path. */
    @ParameterizedTest
    @EnumSource
    void today_anUnknownBankSetsNoFailureFlag(Step step) {
        Map<String, Object> job = step.job("MSISDN", PHONE);
        job.put(step == Step.LOAN ? "accountHoldingInstitutionId" : "tenantId", "nobank");

        completes(step.jobType, job, step == Step.LOAN ? noCode() : unknownBank());
        assertThat(received()).isEmpty();
    }

    @Test
    void today_aFourthConflictIsARefusal() {
        answer("acc-1");
        answerConflictFirst(5, TRANSFERS);

        assertThat(completed(Step.COMMIT)).containsEntry("errorCode", "error.msg.platform.service.query.conflict")
                .containsEntry("transferCreateFailed", true);
        assertThat(received()).hasSize(5);
    }

    /** Fineract may have moved the money before it failed. */
    @ParameterizedTest
    @EnumSource
    void today_aServerErrorInJsonIsARefusalWithoutACode(Step step) {
        answer("acc-1");
        answer("POST", BOTH, 500, SERVER_ERROR);

        Map<String, Object> completed = completed(step);

        assertThat(completed).containsEntry("errorCode", null).containsEntry("errorInformation", null).containsEntry("isErrorHandled",
                true);
        assertThat(completed.get(step.failureFlag)).isEqualTo(step.api() ? null : true);
    }

    @ParameterizedTest
    @EnumSource(mode = EnumSource.Mode.EXCLUDE, names = "LOAN")
    void today_aTransferIsSentWithoutAnAccountWhenTheLookupFails(Step step) {
        answer("POST", TRANSFERS, 200, ANSWER);
        for (int status : List.of(404, 500)) {
            FINERACT.resetRequests();
            answer("GET", "/interoperation/parties/.*", status, SERVER_ERROR);

            completed(step);

            assertThat(received()).containsExactly(lookup("MSISDN/" + PHONE),
                    step.request(code(step), "", step == Step.DEPOSIT ? "100.10" : "100.1", ""));
        }
    }

    @ParameterizedTest
    @EnumSource
    void today_aServerErrorThatIsNotJson(Step step) {
        answer("acc-1");
        answer("POST", BOTH, 502, GATEWAY_ERROR);
        assertUnreadable(step, run(step));

        if (step != Step.LOAN) {
            answer("GET", "/interoperation/parties/.*", 502, GATEWAY_ERROR);
            assertUnreadable(step, run(step));
        }
    }

    /** Two steps are tried again at once; the others say nothing, so Zeebe waits until the job times out. */
    private static void assertUnreadable(Step step, Outcome outcome) {
        if (step == Step.DEPOSIT || step == Step.LOAN) {
            assertThat(outcome).isEqualTo(new Outcome(null, 2, Duration.ZERO, outcome.message()));
            assertThat(outcome.message()).startsWith("Unexpected character ('<' (code 60))");
        } else {
            assertThat(outcome).isEqualTo(TOLD_NOTHING);
        }
    }

    @ParameterizedTest
    @EnumSource
    void today_noAnswerIsNotReported(Step step) {
        assertThat(runWhileFineractIsDown(step.jobType, step.job("MSISDN", PHONE))).isEqualTo(TOLD_NOTHING);

        answer("acc-1");
        loseAnswer("POST", BOTH);
        assertThat(run(step)).isEqualTo(TOLD_NOTHING);
    }

    @Test
    void today_aLargeNumberIsSentWithAnExponent() {
        answer("acc-1");
        answer("POST", TRANSFERS, 200, ANSWER);
        Map<String, Object> job = Step.BOOK.job("MSISDN", PHONE);
        job.put("amount", Map.of("amount", 10_000_000.0, "currency", "UGX"));

        completed(Step.BOOK.jobType, job);

        assertThat(requests().getLast().getBodyAsString()).contains("\"amount\":{\"amount\":1.0E+7,\"currency\":\"UGX\"}");
    }

    private void assertRefused(Step step, int status, String refusal, String errorCode, String errorInformation) {
        FINERACT.resetAll();
        answer("acc-1");
        answer("POST", BOTH, status, refusal);
        Map<String, Object> job = step.job("MSISDN", PHONE);

        Map<String, Object> completed = completed(step.jobType, job);

        Map<String, Object> added = new HashMap<>(refused(refusal, errorCode, errorInformation));
        if (step.api()) {
            // see today_aRefusedHoldOrBookingSetsNoFailureFlag
            List.of("transferCreateFailed", "transferPrepareFailed", "fineractResponseBody").forEach(completed::remove);
            added.remove("fineractResponseBody");
        } else {
            added.put("transferCreateFailed", true);
            added.put(step.failureFlag, true);
        }
        assertVariables(job, completed, added);
        assertThat(received()).hasSize(step == Step.LOAN ? 1 : 2).last().isEqualTo(step.request(code(step)));
    }
}
