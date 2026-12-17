package org.mifos.connector.ams.authorization;

import static org.assertj.core.api.Assertions.assertThat;

import java.math.BigDecimal;
import org.junit.jupiter.api.Test;
import org.mifos.connector.common.ams.dto.InteropAccountDTO;
import org.mifos.connector.common.ams.dto.SavingsAccountStatusType;

/** PHEE-493: the payer bank's funds check. */
class BatchFundsCheckTest {

    private static InteropAccountDTO account(SavingsAccountStatusType status, String currency, String available) {
        InteropAccountDTO account = new InteropAccountDTO();
        account.setStatus(status);
        account.setCurrency(currency);
        account.setAvailableBalance(new BigDecimal(available));
        return account;
    }

    @Test
    void enoughFundsIsApproved_includingAnExactBalance() {
        assertThat(BatchFundsCheck.decide("c1", account(SavingsAccountStatusType.ACTIVE, "USD", "500.00"), "USD", new BigDecimal("120.50")))
                .isEqualTo(new BatchFundsCheck.Answer("c1", "Y", null));
        assertThat(BatchFundsCheck.decide("c1", account(SavingsAccountStatusType.ACTIVE, "USD", "120.50"), "usd", new BigDecimal("120.5"))
                .status()).isEqualTo("Y");
    }

    @Test
    void tooLittleIsDeclined_withoutGivingTheBalanceAway() {
        BatchFundsCheck.Answer answer = BatchFundsCheck.decide("c2", account(SavingsAccountStatusType.ACTIVE, "USD", "99.99"), "USD",
                new BigDecimal("100"));
        assertThat(answer.status()).isEqualTo("N");
        assertThat(answer.reason()).isEqualTo("Insufficient funds in the payer's account").doesNotContain("99.99");
        assertThat(answer.clientCorrelationId()).isEqualTo("c2");
    }

    @Test
    void anUnknownPayer_anInactiveAccount_orAnotherCurrencyIsDeclined() {
        assertThat(BatchFundsCheck.decide("c3", null, "USD", BigDecimal.ONE).reason()).isEqualTo("The payer has no account at this bank");
        assertThat(BatchFundsCheck.decide("c3", account(SavingsAccountStatusType.CLOSED, "USD", "500"), "USD", BigDecimal.ONE).reason())
                .isEqualTo("The payer's account isn't active");
        assertThat(BatchFundsCheck.decide("c3", account(SavingsAccountStatusType.ACTIVE, "KES", "500"), "USD", BigDecimal.ONE).reason())
                .isEqualTo("The payer's account is in KES, not USD");
    }
}
