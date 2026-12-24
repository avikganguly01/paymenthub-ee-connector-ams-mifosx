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

    /** The account in the job. The lookup finds acc-1, and that one counts. */
    private static final String QUOTES_ACCOUNT = "acc-from-the-quote";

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
        /** Null if the connector makes one up; see {@link #today_aCodeMadeUpByTheConnectorIsNewOnEachTry}. */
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
            job.putAll(Map.of("initiator", "PAYER", "initiatorType", "BUSINESS", "scenario", "TRANSFER", "note", "rent",
                    "externalAccountId", QUOTES_ACCOUNT));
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

        /** The request that moves the money. {@code extra} is a piece of JSON. */
        String request(String code, String amount, String extra) {
            if (this == LOAN) {
                return "bluebank POST loan:" + REPAYMENT + " application/json " + json("""
                        {"transactionDate":"24 December 2026","transactionAmount":"%s","locale":"en","dateFormat":"dd MMMM yyyy"}"""
                        .formatted(amount));
            }
            return "greenbank POST interop:" + TRANSFERS + "?action=" + action + " application/json " + json("""
                    {"transactionCode":"%s","transferCode":"%s","accountId":"acc-1","amount":{"amount":%s,"currency":"USD"},
                    "transactionRole":"%s"%s}""".formatted(this == COMMIT ? "book-1" : "tx-1", code, amount, role, extra));
        }

        String request(String code) {
            return request(code, amount("100.10", "100.1"), "");
        }

        /** Two steps read the text in channelRequest, the others a number, which has no trailing zero. */
        String amount(String text, String number) {
            return this == DEPOSIT || this == LOAN ? text : number;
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
        return "greenbank GET interop:/interoperation/parties/" + party;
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

    private static List<String> transfersSent() {
        return received().stream().filter(sent -> sent.contains(" POST ")).toList();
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
        if (step != Step.LOAN) { // see today_aLoanRepaymentHasNoIdempotencyKey
            assertThat(keysSent()).containsOnlyNulls();
        }
    }

    @ParameterizedTest
    @EnumSource(mode = EnumSource.Mode.EXCLUDE, names = "LOAN")
    void anAliasWithASpaceIsLookedUpAsItIs(Step step) {
        answer("acc-1");
        answer("POST", TRANSFERS, 200, ANSWER);

        completed(step.jobType, step.job("ALIAS", "my alias"));

        assertThat(received()).containsExactly(lookup("ALIAS/my%20alias"), step.request(code(step)));
    }

    @ParameterizedTest
    @EnumSource(mode = EnumSource.Mode.EXCLUDE, names = "LOAN")
    void theAccountOfTheQuoteIsUsedWhenNobodyHasTheIdentifier(Step step) {
        answer("GET", PARTIES, 404, refusal("error.msg.interop.account.not.found"));
        answer("POST", TRANSFERS, 200, ANSWER);
        Map<String, Object> job = step.job("MSISDN", PHONE);

        Map<String, Object> completed = completed(step.jobType, job);

        assertVariables(job, completed, step.done(code(step), ANSWER, "code-from-fineract"));
        assertThat(received()).containsExactly(lookup("MSISDN/" + PHONE), step.request(code(step)).replace("acc-1", QUOTES_ACCOUNT));
    }

    /**
     * Only the code is compared: today the transfer is sent without an account, and its refusal is the one reported.
     */
    @ParameterizedTest
    @EnumSource(mode = EnumSource.Mode.EXCLUDE, names = "LOAN")
    void withoutAnyAccountTheStepIsRefused(Step step) {
        answer("GET", PARTIES, 404, refusal("error.msg.interop.account.not.found"));
        answer("POST", TRANSFERS, 400, refusal("validation.msg.interoperation.transfer.accountId.cannot.be.blank"));
        Map<String, Object> job = step.job("MSISDN", PHONE);
        job.remove("externalAccountId");

        Map<String, Object> completed = completed(step.jobType, job);

        assertThat(completed).containsEntry("errorCode", "PayerNotFound");
        if (!step.api()) { // see today_aRefusedHoldOrBookingSetsNoFailureFlag
            assertThat(completed).containsEntry(step.failureFlag, true);
        }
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
        String detailed = refusal(fineractsCode);
        String brief = refusalWithoutDetails(fineractsCode);
        for (Step step : Step.values()) {
            if (step.action.equals("PREPARE") && errorCode.equals("PayerInsufficientBalance")) {
                continue; // see today_aHoldIsRefusedWithoutBeingLookedUp
            }
            assertRefused(step, detailed, errorCode, hubError(errorCode, description, detailed, "Not possible."));
            assertRefused(step, brief, errorCode, hubError(errorCode, description, brief, "Refused."));
        }
    }

    @ParameterizedTest
    @EnumSource
    void aTransferRefusedWithA404IsARefusal(Step step) {
        answer("acc-1");
        answer("POST", BOTH, 404, refusalWithoutDetails("error.msg.interop.account.not.found"));

        assertThat(completed(step)).containsEntry("errorCode", "PayerNotFound").containsEntry("isErrorHandled", true);
        assertThat(transfersSent()).containsExactly(step.request(code(step)));
    }

    @ParameterizedTest
    @ValueSource(strings = { "error.msg.interop.transfer.already.committed", "error.msg.interop.transfer.already.on.hold" })
    void aRepeatedPostingIsDoneAndARepeatedReleaseOrLoanIsRefused(String code) {
        for (Step step : List.of(Step.BOOK, Step.COMMIT, Step.DEPOSIT)) {
            FINERACT.resetRequests();
            answer("acc-1");
            answer("POST", TRANSFERS, 403, refusal(code));
            Map<String, Object> job = step.job("MSISDN", PHONE);

            Map<String, Object> completed = completed(step.jobType, job);

            String sent = codeSent();
            assertVariables(job, completed, step.done(sent, "{\"transferCode\":\"%s\",\"alreadyPosted\":true}".formatted(sent), sent));
            assertThat(received()).containsExactly(lookup("MSISDN/" + PHONE), step.request(sent));
        }
        assertRefused(Step.RELEASE, refusal(code), code, "Not possible.");
        assertRefused(Step.LOAN, refusal(code), code, "Not possible.");
    }

    @ParameterizedTest
    @EnumSource
    void aConflictIsTriedAgainThreeTimes(Step step) {
        answer("acc-1");
        answer("POST", BOTH, 200, ANSWER);
        answerConflictFirst(3, BOTH);
        Map<String, Object> job = step.job("MSISDN", PHONE);

        Map<String, Object> completed = completed(step.jobType, job);

        assertVariables(job, completed, step.done(code(step), ANSWER, "code-from-fineract"));
        assertThat(transfersSent()).hasSize(4).containsOnly(step.request(code(step)));
        if (step != Step.LOAN) { // the pauses of the loan are to change
            // at least 200, 400 and 600 ms; the clock may be a little off
            List<LoggedRequest> requests = requests();
            assertThat(Duration.between(requests.get(1).getLoggedDate().toInstant(), requests.getLast().getLoggedDate().toInstant()))
                    .isGreaterThan(Duration.ofMillis(1190));
        }
    }

    /** Some HTTP clients repeat a request by themselves after these answers, and that can pay twice. */
    @ParameterizedTest
    @EnumSource
    void aTransferIsSentOnce(Step step) {
        answer("acc-1");
        loseAnswer("POST", BOTH);
        run(step);
        for (int status : List.of(503, 429)) {
            answer("POST", BOTH, status, SERVER_ERROR);
            run(step);
        }
        assertThat(transfersSent()).hasSize(3);
    }

    @ParameterizedTest
    @EnumSource(mode = EnumSource.Mode.EXCLUDE, names = "LOAN")
    void aFeeAndACommissionAreSentWithTheTransactionTypeAndTheNote(Step step) {
        answer("acc-1");
        answer("POST", TRANSFERS, 200, ANSWER);
        String fee = ",\"fspFee\":{\"amount\":1.5,\"currency\":\"USD\"}";
        String commission = ",\"fspCommission\":{\"amount\":0.25,\"currency\":\"USD\"}";
        String type = step == Step.DEPOSIT ? "\"initiator\":\"PAYEE\",\"initiatorType\":\"CONSUMER\",\"scenario\":\"DEPOSIT\""
                : "\"initiator\":\"PAYER\",\"initiatorType\":\"BUSINESS\",\"scenario\":\"TRANSFER\"";
        String typeAndNote = ",\"transactionType\":{" + type + "},\"note\":\"rent\"";
        Map<String, Object> job = step.job("MSISDN", PHONE);

        job.put("fspFee", money("1.5"));
        assertSent(step, job, typeAndNote + fee);
        job.put("fspCommission", money("0.25"));
        assertSent(step, job, typeAndNote + fee + commission);
        job.remove("fspFee");
        assertSent(step, job, typeAndNote + commission);
    }

    private void assertSent(Step step, Map<String, Object> job, String extra) {
        completed(step.jobType, job);
        assertThat(received().getLast()).isEqualTo(step.request(code(step), step.amount("100.10", "100.1"), extra));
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

            assertThat(received().getLast()).isEqualTo(step.request(code(step), step.amount(amount, asNumber), ""));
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

        assertThat(received().getLast()).isEqualTo(Step.COMMIT.request("tx-1").replace("book-1", "tx-1"));
    }

    @ParameterizedTest
    @ValueSource(strings = { "{}", "not JSON" })
    void aCreditWithoutACodeStopsForAPerson(String switchTransferRequest) {
        Map<String, Object> job = Step.COMMIT.job("MSISDN", PHONE);
        job.put("switchTransferRequest", switchTransferRequest);

        stopsForAPerson(Step.COMMIT.jobType, job, "No transfer code: switchTransferRequest has no transferId, or transactionId is missing");
    }

    // What later pull requests change on purpose, and what looks like a bug

    /** The booking and the release make one up only if the job has none. */
    @ParameterizedTest
    @EnumSource(mode = EnumSource.Mode.EXCLUDE, names = { "COMMIT", "LOAN" })
    void today_aCodeMadeUpByTheConnectorIsNewOnEachTry(Step step) {
        answer("acc-1");
        answer("POST", TRANSFERS, 200, ANSWER);
        Map<String, Object> job = step.job("MSISDN", PHONE);
        if (step.code != null) {
            job.remove("transferCode");
        }

        completed(step.jobType, job);
        String first = codeSent();
        completed(step.jobType, job);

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
        String code = "validation.msg.something";
        answer("acc-1");
        answer("POST", TRANSFERS, 403, refusal(code));

        completes(step.jobType, step.job("MSISDN", PHONE), Map.of("errorCode", code, "errorInformation", "Not possible.", "errorPayload",
                parsed(refusal(code)), "isErrorHandled", true, "fineractResponseBody",
                "ErrorResponse(developerMessage=The request was refused., httpStatusCode=403, defaultUserMessage=Refused., "
                        + "userMessageGlobalisationCode=validation.msg.domain.rule.violation, errors=[FineractError("
                        + "developerMessage=Not possible: 7, defaultUserMessage=Not possible., "
                        + "userMessageGlobalisationCode=validation.msg.something, parameterName=id, value=7, args=[Args(value=7)])])"));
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

    /** The first try may have made the hold. */
    @ParameterizedTest
    @CsvSource({ "error.msg.interop.transfer.already.on.hold, error.msg.interop.transfer.already.on.hold",
            "error.msg.interop.transfer.already.committed, error.msg.interop.transfer.already.committed",
            "error.msg.savingsaccount.transaction.insufficient.account.balance, PayerInsufficientBalance",
            "error.msg.savingsaccount.transaction.insufficient.account.balance.withdraw, PayerInsufficientBalance" })
    void today_aHoldIsRefusedWithoutBeingLookedUp(String fineractsCode, String errorCode) {
        for (Step step : List.of(Step.HOLD, Step.HOLD_API)) {
            FINERACT.resetRequests();
            answer("acc-1");
            answer("POST", TRANSFERS, 403, refusal(fineractsCode));

            Map<String, Object> completed = completed(step);

            assertThat(completed).containsEntry("errorCode", errorCode);
            assertThat(completed.get(step.failureFlag)).isEqualTo(step.api() ? null : true);
            assertThat(received()).hasSize(2);
        }
    }

    @ParameterizedTest
    @ValueSource(ints = { 400, 409 })
    void today_anUnknownCodeIsARefusal(int status) {
        for (Step step : Step.values()) {
            answer("acc-1");
            answer("POST", BOTH, status, refusal("error.msg.something.else"));

            assertThat(completed(step)).containsEntry("errorCode", "error.msg.something.else")
                    .containsEntry("errorInformation", "Not possible.").containsEntry("isErrorHandled", true);
        }
        assertThat(transfersSent()).hasSize(Step.values().length);
    }

    @Test
    void today_aFourthConflictIsARefusal() {
        answer("acc-1");
        answerConflictFirst(5, TRANSFERS);

        assertThat(completed(Step.COMMIT)).containsEntry("errorCode", "error.msg.platform.service.query.conflict")
                .containsEntry("transferCreateFailed", true);
        assertThat(transfersSent()).hasSize(4);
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
    void today_aTransferIsSentAfterAnUnclearLookup(Step step) {
        answer("POST", TRANSFERS, 200, ANSWER);
        Map<String, Object> job = step.job("MSISDN", PHONE);
        for (int status : List.of(404, 500)) {
            answer("GET", PARTIES, status, SERVER_ERROR);
            completed(step.jobType, job);
            assertThat(received().getLast()).isEqualTo(step.request(code(step)).replace("acc-1", QUOTES_ACCOUNT));
        }

        job.remove("externalAccountId");
        completed(step.jobType, job);
        assertThat(transfersSent()).hasSize(3).last().asString().doesNotContain("accountId");
    }

    /** The money has moved. */
    @ParameterizedTest
    @EnumSource(names = { "HOLD_API", "BOOK" })
    void today_anAnswerWithoutATransferCodeIsNotReported(Step step) {
        answer("acc-1");
        for (String body : List.of("{}", "")) {
            answer("POST", TRANSFERS, 200, body);
            assertThat(run(step)).isEqualTo(TOLD_NOTHING);
        }
        assertThat(transfersSent()).hasSize(2);
    }

    @ParameterizedTest
    @EnumSource
    void today_aServerErrorThatIsNotJson(Step step) {
        answer("acc-1");
        answer("POST", BOTH, 502, GATEWAY_ERROR);
        assertUnreadable(step, run(step));

        if (step != Step.LOAN) {
            answer("GET", PARTIES, 502, GATEWAY_ERROR);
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

    private void assertRefused(Step step, String refusal, String errorCode, String errorInformation) {
        FINERACT.resetAll();
        answer("acc-1");
        answer("POST", BOTH, 403, refusal);
        answer("GET", "/savingsaccounts/external-id/.*", 200, "{\"transactions\":[]}");
        Map<String, Object> job = step.job("MSISDN", PHONE);

        Map<String, Object> completed = completed(step.jobType, job);

        Map<String, Object> added = new HashMap<>(refused(refusal, errorCode, errorInformation));
        if (step.api()) {
            // see today_aRefusedHoldOrBookingSetsNoFailureFlag
            assertThat(completed).doesNotContainEntry(step.failureFlag, false);
            List.of("transferCreateFailed", "transferPrepareFailed", "fineractResponseBody").forEach(completed::remove);
            added.remove("fineractResponseBody");
        } else {
            added.put("transferCreateFailed", true);
            added.put(step.failureFlag, true);
        }
        assertVariables(job, completed, added);
        assertThat(transfersSent()).containsExactly(step.request(code(step)));
    }
}
