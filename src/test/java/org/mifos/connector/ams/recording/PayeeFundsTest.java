package org.mifos.connector.ams.recording;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.okJson;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathMatching;
import static org.assertj.core.api.Assertions.assertThat;

import com.github.tomakehurst.wiremock.http.Fault;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.mifos.connector.ams.recording.MoneyStepsTest.Step;
import org.mifos.connector.common.worker.WorkerHarness.Outcome;

/** Crediting the payee when Fineract loses an answer, and when the switch's transfer has expired. */
class PayeeFundsTest extends FineractRecording {

    private static final String MONEY = "/interoperation/trans.*";
    /** Fineract's code for a repeated deposit. */
    private static final String ALREADY_CREDITED = "error.msg.interop.transfer.already.on.hold";

    @ParameterizedTest
    @EnumSource(names = { "COMMIT", "DEPOSIT", "LOAN" })
    void aLostAnswerIsNotASecondCredit(Step step) {
        String key = step == Step.LOAN ? "tx-1" : "switch-1-PAYEE";
        String stored = "{\"commandId\":55}";
        answer("acc-1");
        answer("POST", MONEY, 403, refusal(ALREADY_CREDITED));
        answerKey(key, aResponse().withFault(Fault.EMPTY_RESPONSE));
        isTriedAgain(step.jobType, step.job("MSISDN", PHONE), NO_ANSWER);

        answerKey(key, aResponse().withHeader("x-served-from-cache", "true").withBody(stored));

        completes(step.jobType, step.job("MSISDN", PHONE), step.done(step.code, stored, null));
    }

    /** Fineract looks for open loans only, and does so before it looks at the key. */
    @Test
    void aLoanPaidOffByALostTryStopsForAPerson() {
        Map<String, Object> job = Step.LOAN.job("MSISDN", PHONE);
        answer("POST", MONEY, 404, refusal("error.msg.loan.account.id.invalid"));

        Outcome lastTry = zeebe.run(Step.LOAN.jobType, job, 1, 1);

        assertThat(lastTry.completed()).isNull();
        assertThat(lastTry.retriesLeft()).isZero();
        assertThat(lastTry.message()).contains("may have paid it off");
    }

    /** This time in UTC, with an offset, and without one, which means UTC. */
    private static List<String> written(Instant time) {
        return List.of(time.toString(), time.atOffset(ZoneOffset.ofHours(5)).toString(),
                LocalDateTime.ofInstant(time, ZoneOffset.UTC).toString());
    }

    private static Map<String, Object> job(Step step, String expiration) {
        Map<String, Object> job = step.job("MSISDN", PHONE);
        job.put("switchTransferRequest", "{\"transferId\":\"switch-1\",\"expiration\":\"%s\"}".formatted(expiration));
        return job;
    }

    private static void answerWithDeposits(String deposits) {
        answer("acc-1");
        answer("GET", "/savingsaccounts/external-id/acc-1", 200, "{\"id\":11}");
        answer("GET", "/savingsaccounts/11/transactions/search", 200, "{\"content\":[" + deposits + "]}");
    }

    /** The payer got the money back. */
    @ParameterizedTest
    @EnumSource(names = { "COMMIT", "DEPOSIT" })
    void anExpiredTransferIsNotCredited(Step step) {
        answerWithDeposits("");
        for (String expiration : written(Instant.now().minus(Duration.ofHours(1)))) {
            assertThat(completed(step.jobType, job(step, expiration))).containsEntry("transferCreateFailed", true)
                    .containsEntry("errorCode", "TransferExpired");
        }
        assertThat(received()).noneMatch(request -> request.contains("POST"));
    }

    @ParameterizedTest
    @EnumSource(names = { "COMMIT", "DEPOSIT" })
    void anExpiredTransferThatWasCreditedStopsForAPerson(Step step) {
        answerWithDeposits("{\"transactionType\":{\"id\":1},\"paymentDetailData\":{\"receiptNumber\":\"switch-1\"}}");

        Outcome outcome = zeebe.run(step.jobType, job(step, "2026-01-01T00:00:00Z"));

        assertThat(outcome.completed()).isNull();
        assertThat(outcome.retriesLeft()).isZero();
        assertThat(outcome.message()).startsWith("The transfer has expired, but the payee has the money.");
        assertThat(received()).noneMatch(request -> request.contains("POST"));
    }

    @ParameterizedTest
    @EnumSource(names = { "COMMIT", "DEPOSIT" })
    void aTransferThatExpiresDuringTheLookupIsNotCredited(Step step) {
        answerWithDeposits("");
        FINERACT.stubFor(get(urlPathMatching(".*" + PARTIES)).willReturn(okJson("{\"accountId\":\"acc-1\"}").withFixedDelay(800)));

        assertThat(completed(step.jobType, job(step, Instant.now().plusMillis(500).toString()))).containsEntry("errorCode",
                "TransferExpired");
        assertThat(received()).noneMatch(request -> request.contains("POST"));
    }

    @ParameterizedTest
    @EnumSource(names = { "COMMIT", "DEPOSIT" })
    void aTransferIsCreditedUntilItExpires(Step step) {
        answerWithDeposits("");
        answer("POST", MONEY, 200, "{}");
        for (String expiration : written(Instant.now().plus(Duration.ofHours(1)))) {
            assertThat(completed(step.jobType, job(step, expiration))).containsEntry("transferCreateFailed", false);
        }
    }

    @ParameterizedTest
    @EnumSource(names = { "COMMIT", "DEPOSIT" })
    void anUnreadableExpiryStopsForAPerson(Step step) {
        stopsForAPerson(step.jobType, job(step, "never"), "The expiration in switchTransferRequest can't be read");
    }
}
