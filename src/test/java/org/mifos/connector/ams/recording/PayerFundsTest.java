package org.mifos.connector.ams.recording;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static org.assertj.core.api.Assertions.assertThat;

import com.github.tomakehurst.wiremock.client.ResponseDefinitionBuilder;
import com.github.tomakehurst.wiremock.http.Fault;
import java.util.Map;
import java.util.Objects;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mifos.connector.ams.recording.MoneyStepsTest.Step;
import org.mifos.connector.common.worker.WorkerHarness.Outcome;
import org.springframework.beans.factory.annotation.Value;

/** Holding, booking and releasing the payer's money when Fineract loses an answer or refuses. */
class PayerFundsTest extends FineractRecording {

    private static final String TRANSFERS = "/interoperation/transfers";
    private static final String NO_SUCH_HOLD = "error.msg.interop.onhold.transfer.missing";
    /** Fineract's code for a repeated hold. It swaps this one and the one for a repeated booking. */
    private static final String ALREADY_HELD = "error.msg.interop.transfer.already.committed";

    @Value("${zeebe.client.max-execution-threads}")
    private int threads;

    /** The payer's identifier still belongs to the account that has the hold. */
    private static Map<String, Object> job(Step step) {
        Map<String, Object> job = step.job("MSISDN", PHONE);
        job.put("externalAccountId", "acc-1");
        return job;
    }

    @Test
    void aLostAnswerWithTooLittleLeftIsAHold() {
        answer("acc-1");
        answer("POST", TRANSFERS, 403, refusal("error.msg.savingsaccount.transaction.insufficient.account.balance"));
        answerKey("tx-1-PAYER", aResponse().withFault(Fault.EMPTY_RESPONSE));
        isTriedAgain("block-funds", job(Step.HOLD), NO_ANSWER);

        String stored = "{\"transferCode\":\"tx-1\"}";
        answerKey("tx-1-PAYER", aResponse().withHeader("x-served-from-cache", "true").withBody(stored));
        completes("block-funds", job(Step.HOLD), Step.HOLD.done("tx-1", stored, null));
    }

    @ParameterizedTest
    @EnumSource(names = { "BOOK", "RELEASE" })
    void aLostAnswerIsNotASecondBookingOrRelease(Step step) {
        String key = "code-1-" + step.role;
        String stored = "{\"transferCode\":\"code-1\"}";
        answer("acc-1");
        answerKey(key, aResponse().withFault(Fault.EMPTY_RESPONSE));
        isTriedAgain(step.jobType, job(step), NO_ANSWER);

        answerKey(key, aResponse().withHeader("x-served-from-cache", "true").withBody(stored));
        completes(step.jobType, job(step), step.done("code-1", stored, "code-1"));

        assertThat(requests()).extracting(request -> request.getHeader("Idempotency-Key")).filteredOn(Objects::nonNull).containsExactly(key,
                key);
    }

    @Test
    void aHoldThisStepDidNotMakeStopsForAPerson() {
        answer("acc-1");
        answer("POST", TRANSFERS, 403, refusal(ALREADY_HELD));

        Outcome outcome = zeebe.run("block-funds", job(Step.HOLD));

        assertThat(outcome.retriesLeft()).isZero();
        assertThat(outcome.message()).contains("money is probably held");
    }

    /** An operator can let a workflow do so. */
    @Test
    void aRefusedBookingIsTriedAnew() {
        String booked = "{\"transferCode\":\"code-1\"}";
        ResponseDefinitionBuilder refused = aResponse().withStatus(403).withBody(refusal("error.msg.savings.account.blocked"));
        answer("acc-1");
        answer("POST", TRANSFERS, 200, booked);
        answerKey("code-1-PAYER", refused);
        assertThat(completed("book-funds", job(Step.BOOK))).containsEntry("transferCreateFailed", true);

        answerKey("code-1-PAYER", refused.withHeader("x-served-from-cache", "true"));

        completes("book-funds", job(Step.BOOK), Step.BOOK.done("code-1", booked, "code-1"));
    }

    private static void answerNoSuchHold(int status, String withdrawals) {
        answer("acc-1");
        answer("POST", TRANSFERS, 404, refusal(NO_SUCH_HOLD));
        answer("GET", "/savingsaccounts/external-id/acc-1", 200, "{\"id\":11}");
        answer("GET", "/savingsaccounts/11/transactions/search", status, withdrawals);
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = "acc-1")
    void aRepeatedReleaseIsDone(String accountOfTheQuote) {
        answerNoSuchHold(200, "{\"content\":[]}");
        Map<String, Object> job = job(Step.RELEASE);
        job.put("externalAccountId", accountOfTheQuote);

        completes("release-block", job, Step.RELEASE.done("code-1", "{\"transferCode\":\"code-1\"}", null));
    }

    /** The hold can still be there. */
    @Test
    void aReleaseFailsWhenTheIdentifierHasMovedToAnotherAccount() {
        answerNoSuchHold(200, "{\"content\":[]}");
        Map<String, Object> job = job(Step.RELEASE);
        job.put("externalAccountId", "acc-2");

        assertThat(completed("release-block", job)).containsEntry("transferReleaseFailed", true).containsEntry("errorCode", NO_SUCH_HOLD);
    }

    @Test
    void aReleaseAfterTheMoneyLeftFails() {
        answerNoSuchHold(200, """
                {"content":[{"transactionType":{"id":2},"paymentDetailData":{"receiptNumber":"code-1"}}]}""");

        assertThat(completed("release-block", job(Step.RELEASE))).containsEntry("transferReleaseFailed", true).containsEntry("errorCode",
                NO_SUCH_HOLD);
    }

    @Test
    void anUnclearLookupIsRetried() {
        answerNoSuchHold(500, SERVER_ERROR);

        isTriedAgain("release-block", job(Step.RELEASE), "HTTP 500");
    }

    /** A job that waits too long for a thread is handed out again, and its money step runs twice. */
    @Test
    void noMoreJobsThanThreads() {
        assertThat(zeebe.jobTypes().stream().mapToInt(zeebe::maxJobsActive).sum()).isLessThanOrEqualTo(threads);
    }
}
