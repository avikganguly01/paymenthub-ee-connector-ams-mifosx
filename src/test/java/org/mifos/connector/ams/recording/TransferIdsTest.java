package org.mifos.connector.ams.recording;

import static org.assertj.core.api.Assertions.assertThat;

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

    @ParameterizedTest
    @CsvSource({ "BOOK, transferCode", "RELEASE, transferCode", "DEPOSIT, switchTransferRequest" })
    void withoutACodeTheTransactionIdIsSent(Step step, String missing) {
        Map<String, Object> job = step.job("MSISDN", PHONE);
        job.remove(missing);

        completed(step.jobType, job);

        assertThat(requests().getLast().getBodyAsString()).contains("\"transferCode\":\"tx-1\"");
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

    @ParameterizedTest
    @EnumSource(names = { "HOLD", "BOOK", "RELEASE" })
    void aPayersStepWithoutAnyIdStopsForAPerson(Step step) {
        Map<String, Object> job = step.job("MSISDN", PHONE);
        job.keySet().removeAll(List.of("transactionId", "transferCode"));

        stopsForAPerson(step.jobType, job, "Zeebe variable 'transactionId' is missing");
    }
}
