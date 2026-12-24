package org.mifos.connector.ams.recording;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.equalTo;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathMatching;
import static org.assertj.core.api.Assertions.assertThat;

import com.github.tomakehurst.wiremock.client.ResponseDefinitionBuilder;
import com.github.tomakehurst.wiremock.http.Fault;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.mifos.connector.ams.recording.MoneyStepsTest.Step;
import org.mifos.connector.common.worker.WorkerHarness.Outcome;

/** Holding, booking and releasing the payer's money when Fineract loses an answer, refuses, or is down. */
class PayerFundsTest extends FineractRecording {

    private static final String TRANSFERS = "/interoperation/transfers";
    private static final String NO_SUCH_HOLD = "error.msg.interop.onhold.transfer.missing";
    /** Fineract's code for a repeated hold. It swaps this one and the one for a repeated booking. */
    private static final String ALREADY_HELD = "error.msg.interop.transfer.already.committed";
    private static final String NO_ANSWER = "No answer: NoHttpResponseException";

    private static Map<String, Object> job(Step step) {
        return step.job("MSISDN", PHONE);
    }

    private void assertTriedAgain(Step step, String message) {
        assertThat(zeebe.run(step.jobType, job(step))).isEqualTo(new Outcome(null, 2, Duration.ofSeconds(10), message));
    }

    private static void answerTheKeyOfTheHold(ResponseDefinitionBuilder answer) {
        FINERACT.stubFor(post(urlPathMatching(".*" + TRANSFERS)).withHeader("Idempotency-Key", equalTo("tx-1-PAYER")).willReturn(answer));
    }

    private void assertARepeatGetsTheFirstAnswer(String codeForAnotherKey) {
        answer("acc-1");
        answer("POST", TRANSFERS, 403, refusal(codeForAnotherKey));

        answerTheKeyOfTheHold(aResponse().withFault(Fault.EMPTY_RESPONSE));
        assertTriedAgain(Step.HOLD, NO_ANSWER);

        String stored = "{\"transferCode\":\"tx-1\"}";
        answerTheKeyOfTheHold(aResponse().withHeader("x-served-from-cache", "true").withBody(stored));
        completes("block-funds", job(Step.HOLD), Step.HOLD.done("tx-1", stored, null));
    }

    @Test
    void aLostAnswerIsNotASecondHold() {
        assertARepeatGetsTheFirstAnswer(ALREADY_HELD);
    }

    @Test
    void aLostAnswerWithTooLittleLeftIsAHold() {
        assertARepeatGetsTheFirstAnswer("error.msg.savingsaccount.transaction.insufficient.account.balance");
    }

    @Test
    void aHoldThisStepDidNotMakeStopsForAPerson() {
        answer("acc-1");
        answer("POST", TRANSFERS, 403, refusal(ALREADY_HELD));

        Outcome outcome = zeebe.run("block-funds", job(Step.HOLD));

        assertThat(outcome.retriesLeft()).isZero();
        assertThat(outcome.message()).contains("money is probably held");
    }

    @Test
    void aBookingWithoutAHoldIsRefused() {
        answer("acc-1");
        answer("POST", TRANSFERS, 404, refusal(NO_SUCH_HOLD));

        assertThat(completed("book-funds", job(Step.BOOK))).containsEntry("transferCreateFailed", true).containsEntry("errorCode",
                NO_SUCH_HOLD);
    }

    private static void answerNoSuchHold(int status, String account) {
        answer("acc-1");
        answer("POST", TRANSFERS, 404, refusal(NO_SUCH_HOLD));
        answer("GET", "/savingsaccounts/external-id/acc-1", status, account);
    }

    @Test
    void aRepeatedReleaseIsDone() {
        answerNoSuchHold(200, "{\"id\":11,\"transactions\":[]}");

        completes("release-block", job(Step.RELEASE),
                Step.RELEASE.done("code-1", "{\"transferCode\":\"code-1\",\"alreadyReleased\":true}", null));
    }

    @Test
    void aReleaseAfterTheMoneyLeftFails() {
        answerNoSuchHold(200, """
                {"id":11,"transactions":[{"transactionType":{"id":2},"paymentDetailData":{"receiptNumber":"code-1"}}]}""");

        assertThat(completed("release-block", job(Step.RELEASE))).containsEntry("transferReleaseFailed", true).containsEntry("errorCode",
                NO_SUCH_HOLD);
    }

    @Test
    void anUnclearLookupIsRetried() {
        answerNoSuchHold(500, SERVER_ERROR);

        assertTriedAgain(Step.RELEASE, "HTTP 500");
    }

    @ParameterizedTest
    @EnumSource(names = { "HOLD", "HOLD_API", "BOOK", "RELEASE" })
    void anUnclearAnswerIsTriedAgain(Step step) {
        answer("acc-1");
        for (int status : List.of(400, 409)) {
            answer("POST", TRANSFERS, status, refusal("error.msg.something.else"));
            assertTriedAgain(step, "HTTP " + status);
        }
        answer("POST", TRANSFERS, 500, SERVER_ERROR);
        assertTriedAgain(step, "HTTP 500");
        answer("POST", TRANSFERS, 502, GATEWAY_ERROR);
        assertTriedAgain(step, "HTTP 502");
        loseAnswer("POST", TRANSFERS);
        assertTriedAgain(step, NO_ANSWER);
    }

    @ParameterizedTest
    @EnumSource(names = { "HOLD", "HOLD_API", "BOOK", "RELEASE" })
    void noTransferIsSentAfterAnUnclearLookup(Step step) {
        for (int status : List.of(404, 500)) {
            answer("GET", PARTIES, status, SERVER_ERROR);
            assertTriedAgain(step, "HTTP " + status);
        }
        assertThat(received()).hasSize(2).noneMatch(request -> request.contains("POST"));
    }

    @ParameterizedTest
    @EnumSource(names = { "HOLD", "HOLD_API", "BOOK", "RELEASE" })
    void fineractDownStopsForAPerson(Step step) {
        List<Integer> triesLeft = whileFineractIsDown(
                () -> Stream.of(3, 2, 1).map(tries -> zeebe.run(step.jobType, job(step), tries, 1).retriesLeft()).toList());

        assertThat(triesLeft).containsExactly(2, 1, 0);
    }

    @ParameterizedTest
    @EnumSource(names = { "HOLD", "HOLD_API", "BOOK", "RELEASE" })
    void anUnknownPayerIsRefusedWithoutATransfer(Step step) {
        answer("GET", PARTIES, 404, refusal("error.msg.interop.account.not.found"));
        Map<String, Object> job = job(step);
        job.remove("externalAccountId");

        assertThat(completed(step.jobType, job)).containsEntry(step.failureFlag, true).containsEntry("errorCode", "PayerNotFound");
        assertThat(received()).hasSize(1);
    }

    @ParameterizedTest
    @EnumSource(names = { "HOLD", "HOLD_API", "BOOK", "RELEASE" })
    void anUnknownBankIsRefused(Step step) {
        Map<String, Object> job = job(step);
        job.put("tenantId", "nobank");
        Map<String, Object> added = new HashMap<>(unknownBank());
        added.put("transferCreateFailed", true);
        added.put(step.failureFlag, true);

        completes(step.jobType, job, added);
    }

    /** The money has moved. */
    @ParameterizedTest
    @EnumSource(names = { "HOLD", "HOLD_API", "BOOK", "RELEASE" })
    void anAnswerWithoutATransferCodeIsDone(Step step) {
        answer("acc-1");
        for (String body : List.of("{}", "")) {
            answer("POST", TRANSFERS, 200, body);
            completes(step.jobType, job(step), step.done(step.code, body, step.code));
        }
    }

    /** A job that waits too long for a thread is handed out again, and its money step runs twice. */
    @Test
    void noMoreJobsThanThreads() {
        assertThat(zeebe.jobTypes().stream().mapToInt(zeebe::maxJobsActive).sum()).isLessThanOrEqualTo(50);
    }
}
