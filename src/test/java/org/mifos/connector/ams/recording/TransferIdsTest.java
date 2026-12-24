package org.mifos.connector.ams.recording;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.matching;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathMatching;
import static org.assertj.core.api.Assertions.assertThat;

import com.github.tomakehurst.wiremock.verification.LoggedRequest;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mifos.connector.ams.recording.MoneyStepsTest.Step;

/** Fineract recognises a second try of a payment step by its ID. */
class TransferIdsTest extends FineractRecording {

    private static final String MONEY = "/interoperation/trans.*";

    @BeforeEach
    void fineractTakesEverything() {
        answer("acc-1");
        answer("POST", MONEY, 200, "{\"transferCode\":\"code-from-fineract\"}");
    }

    private static List<LoggedRequest> payments() {
        return requests().stream().filter(request -> request.getMethod().value().equals("POST")).toList();
    }

    private static List<String> keys() {
        return payments().stream().map(request -> request.getHeader("Idempotency-Key")).toList();
    }

    private void assertTwoTriesSend(String code, Step step, Map<String, Object> job) {
        FINERACT.resetRequests();
        completed(step.jobType, job);
        completed(step.jobType, job);

        assertThat(payments()).extracting(LoggedRequest::getBodyAsString).hasSize(2)
                .allSatisfy(body -> assertThat(body).contains("\"transferCode\":\"" + code + "\""));
    }

    @ParameterizedTest
    @EnumSource(names = { "HOLD", "HOLD_API" })
    void aRepeatedHoldSendsTheSameCode(Step step) {
        assertTwoTriesSend("tx-1", step, step.job("MSISDN", PHONE));
    }

    @ParameterizedTest
    @EnumSource(names = { "BOOK", "RELEASE" })
    void aBookingOrReleaseWithoutTheCodeOfTheHoldSendsTheTransactionId(Step step) {
        Map<String, Object> job = step.job("MSISDN", PHONE);
        job.remove("transferCode");

        assertTwoTriesSend("tx-1", step, job);
    }

    @Test
    void aRepeatedDepositSendsTheSameCode() {
        Map<String, Object> job = Step.DEPOSIT.job("MSISDN", PHONE);
        assertTwoTriesSend("switch-1", Step.DEPOSIT, job);

        job.remove("switchTransferRequest");
        assertTwoTriesSend("tx-1", Step.DEPOSIT, job);
    }

    @Test
    void aDepositWithoutAnyIdStopsForAPerson() {
        Map<String, Object> job = Step.DEPOSIT.job("MSISDN", PHONE);
        job.keySet().removeAll(List.of("switchTransferRequest", "transactionId"));

        stopsForAPerson(Step.DEPOSIT.jobType, job,
                "No transfer code: switchTransferRequest has no transferId, or transactionId is missing");
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = " ")
    void aLoanRepaymentWithoutATransactionIdStopsForAPerson(String transactionId) {
        Map<String, Object> job = Step.LOAN.job("MSISDN", PHONE);
        job.put("transactionId", transactionId);

        stopsForAPerson(Step.LOAN.jobType, job, "Missing job variable transactionId");
    }

    @Test
    void aRepeatedLoanRepaymentSendsTheSameKey() {
        completed(Step.LOAN.jobType, Step.LOAN.job("MSISDN", PHONE));
        completed(Step.LOAN.jobType, Step.LOAN.job("MSISDN", PHONE));

        assertThat(keys()).containsExactly("tx-1", "tx-1");
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void aConflictOnALoanGetsTheNextKey(boolean servedFromCache) {
        answerConflict("tx-1(#[2-5])?", servedFromCache);

        assertThat(completed(Step.LOAN.jobType, Step.LOAN.job("MSISDN", PHONE))).containsEntry("transferCreateFailed", false);

        assertThat(keys()).containsExactly("tx-1", "tx-1#2", "tx-1#3", "tx-1#4", "tx-1#5", "tx-1#6");
        Duration pauses = Duration.between(payments().getFirst().getLoggedDate().toInstant(),
                payments().getLast().getLoggedDate().toInstant());
        // five times 200 ms; the clock may be a little off
        assertThat(pauses.compareTo(Duration.ofMillis(990)) > 0).as("paused for %s", pauses).isEqualTo(!servedFromCache);
    }

    @Test
    void today_aSixthConflictOnALoanIsARefusal() {
        answerConflict(".*", true);

        assertThat(completed(Step.LOAN.jobType, Step.LOAN.job("MSISDN", PHONE))).containsEntry("transferCreateFailed", true)
                .containsEntry("errorCode", "error.msg.platform.service.query.conflict");
        assertThat(keys()).hasSize(6);
    }

    private static void answerConflict(String keys, boolean servedFromCache) {
        FINERACT.stubFor(post(urlPathMatching(".*" + MONEY)).withHeader("Idempotency-Key", matching(keys))
                .willReturn(aResponse().withStatus(409).withHeader("x-served-from-cache", String.valueOf(servedFromCache))
                        .withBody(refusal("error.msg.platform.service.query.conflict"))));
    }

    @ParameterizedTest
    @EnumSource(names = { "HOLD", "BOOK", "RELEASE" })
    void today_noTransferIsSentWithoutACode(Step step) {
        Map<String, Object> job = step.job("MSISDN", PHONE);
        job.keySet().removeAll(List.of("transactionId", "transferCode"));

        assertThat(zeebe.run(step.jobType, job)).isEqualTo(TOLD_NOTHING);
        assertThat(payments()).isEmpty();
    }
}
