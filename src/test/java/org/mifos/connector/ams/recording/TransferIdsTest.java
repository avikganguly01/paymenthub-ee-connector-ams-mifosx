package org.mifos.connector.ams.recording;

import static org.assertj.core.api.Assertions.assertThat;

import com.github.tomakehurst.wiremock.verification.LoggedRequest;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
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
    @CsvSource({ ", Zeebe variable 'transactionId' is missing",
            "' ', 'A payment has no ID, so Fineract couldn''t tell a repeat of it from another payment'" })
    void aLoanRepaymentWithoutATransactionIdStopsForAPerson(String transactionId, String message) {
        Map<String, Object> job = Step.LOAN.job("MSISDN", PHONE);
        job.put("transactionId", transactionId);

        stopsForAPerson(Step.LOAN.jobType, job, message);
    }

    @Test
    void aRepeatedLoanRepaymentSendsTheSameKey() {
        completed(Step.LOAN.jobType, Step.LOAN.job("MSISDN", PHONE));
        completed(Step.LOAN.jobType, Step.LOAN.job("MSISDN", PHONE));

        assertThat(keys()).containsExactly("tx-1", "tx-1");
    }

    @Test
    void aLoanWithAConflictUnderEveryKeyIsTriedAgain() {
        answer("POST", MONEY, 409, refusal("error.msg.platform.service.query.conflict"));

        isTriedAgain(Step.LOAN.jobType, Step.LOAN.job("MSISDN", PHONE), "HTTP 409");

        assertThat(keys()).hasSize(20);
    }

    @ParameterizedTest
    @EnumSource(names = { "HOLD", "BOOK", "RELEASE" })
    void aPayersStepWithoutAnyIdStopsForAPerson(Step step) {
        Map<String, Object> job = step.job("MSISDN", PHONE);
        job.keySet().removeAll(List.of("transactionId", "transferCode"));

        stopsForAPerson(step.jobType, job, "Zeebe variable 'transactionId' is missing");
    }
}
