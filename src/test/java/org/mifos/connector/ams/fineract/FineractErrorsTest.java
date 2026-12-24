package org.mifos.connector.ams.fineract;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mifos.connector.ams.fineract.FineractErrors.FineractError;
import org.springframework.http.HttpStatus;
import org.springframework.web.client.RestClientResponseException;

class FineractErrorsTest {

    private static final String TOO_LITTLE = "error.msg.savingsaccount.transaction.insufficient.account.balance";

    private static FineractError answer(int status, String body) {
        return FineractErrors
                .of(new RestClientResponseException("", HttpStatus.valueOf(status), "text", null, body.getBytes(UTF_8), UTF_8));
    }

    private static FineractError answerWithCode(int status, String code) {
        return answer(status, "{\"userMessageGlobalisationCode\":\"%s\"}".formatted(code));
    }

    @ParameterizedTest
    @ValueSource(strings = { TOO_LITTLE, "error.msg.savingsaccount.transaction.account.is.not.active", "error.msg.client.inactive",
            "error.msg.saving.account.blocked.transaction.not.allowed", "error.msg.savings.account.closed",
            "validation.msg.interoperation.transfer.accountId.cannot.be.blank", "error.msg.interop.account.not.found",
            "error.msg.interop.transaction.not.allowed", "error.msg.currency.currencyCode.invalid",
            "error.msg.interop.transfer.already.committed", "error.msg.interop.transfer.already.on.hold",
            "error.msg.interop.onhold.transfer.missing", "error.msg.savings.account.debit.transaction.not.allowed",
            "error.msg.savings.account.credit.transaction.not.allowed", "error.msg.saving.account.id.invalid",
            "error.msg.accounttransfer.different.currencies", "error.msg.loan.application.repayment.date.on.holiday",
            "error.msg.loan.application.repayment.date.on.non.working.day",
            "error.msg.loan.repayment.or.waiver.cannot.be.made.before.last.transaction.date",
            "error.msg.loan.transaction.cannot.be.a.future.date", "error.msg.loan.transaction.cannot.be.before.disbursement.date",
            "error.msg.loan.must.be.active.fully.paid.or.overpaid",
            "error.msg.loan.repayment.or.waiver.cannot.be.made.before.client.transfer.date",
            "error.msg.loan.transaction.cant.be.created.because.later.charge.refund.exists" })
    void aKnownCodeIsARefusalWithThreeStatusesOnly(String code) {
        for (int status : new int[] { 400, 403, 404 }) {
            assertThat(FineractErrors.isRefusal(answerWithCode(status, code))).as("%s", status).isTrue();
        }
        for (int status : new int[] { 302, 401, 409, 425, 429, 500, 503 }) {
            assertThat(FineractErrors.isRefusal(answerWithCode(status, code))).as("%s", status).isFalse();
        }
    }

    @ParameterizedTest
    @ValueSource(strings = { "error.msg.not.authorized", "validation.msg.not.authorized", "error.msg.something.new",
            "error.msg.about.validation.msg.amount", "error.msg.interop.account.not.found.at.all", "" })
    void anyOtherCodeIsAFault(String code) {
        assertThat(FineractErrors.isRefusal(answerWithCode(403, code))).isFalse();
    }

    @ParameterizedTest
    @ValueSource(strings = { "", "<html>Forbidden</html>", "{}", "[]", "null", "{\"errors\":[]}" })
    void anAnswerWithoutACodeIsAFault(String body) {
        FineractError error = answer(403, body);

        assertThat(error.code()).isNull();
        assertThat(FineractErrors.isRefusal(error)).isFalse();
    }

    @Test
    void theFirstEntrySaysMoreThanTheTopLevel() {
        FineractError error = answer(403, """
                {"userMessageGlobalisationCode":"validation.msg.domain.rule.violation","defaultUserMessage":"Errors exist.",
                "errors":[{"userMessageGlobalisationCode":"%s","defaultUserMessage":"Too little money.","value":"7","args":[{"value":7}]},
                {"userMessageGlobalisationCode":"second"}]}""".formatted(TOO_LITTLE));

        assertThat(error.status()).isEqualTo(403);
        assertThat(error.code()).isEqualTo(TOO_LITTLE);
        assertThat(error.message()).isEqualTo("Too little money.");
        assertThat(error.payload().getErrors()).hasSize(2);
    }

    @ParameterizedTest
    @CsvSource({ "409, error.msg.platform.service.query.conflict, true", "409, error.msg.platform.service.lock.conflict, false",
            "403, error.msg.platform.service.query.conflict, false" })
    void onlyFineractsOwnConflictCounts(int status, String code, boolean conflict) {
        assertThat(FineractErrors.isConflict(answerWithCode(status, code))).isEqualTo(conflict);
    }
}
