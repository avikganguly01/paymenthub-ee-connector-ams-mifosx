package org.mifos.connector.ams.authorization;

import java.math.BigDecimal;
import org.mifos.connector.common.ams.dto.InteropAccountDTO;
import org.mifos.connector.common.ams.dto.SavingsAccountStatusType;

/**
 * The payer bank's answer to GovStack's getAuthorization() (Payments BB §9.1.3 step 3, "Batch Funds Authorization
 * API"): can the payer's account fund the batch? Y when it is active, in the batch's currency, and its available
 * balance (net of holds) covers the amount; otherwise N with the reason (PHEE-493).
 */
public final class BatchFundsCheck {

    public static final String APPROVED = "Y";
    public static final String DECLINED = "N";

    /** The callback's body: GetAuthorizationResponse.yml. */
    public record Answer(String clientCorrelationId, String status, String reason) {

        static Answer approve(String clientCorrelationId) {
            return new Answer(clientCorrelationId, APPROVED, null);
        }

        static Answer decline(String clientCorrelationId, String reason) {
            return new Answer(clientCorrelationId, DECLINED, reason);
        }
    }

    private BatchFundsCheck() {}

    public static Answer decide(String clientCorrelationId, InteropAccountDTO account, String currency, BigDecimal amount) {
        if (account == null) {
            return Answer.decline(clientCorrelationId, "The payer has no account at this bank");
        }
        if (account.getStatus() != SavingsAccountStatusType.ACTIVE) {
            return Answer.decline(clientCorrelationId, "The payer's account isn't active");
        }
        if (currency == null || !currency.equalsIgnoreCase(account.getCurrency())) {
            return Answer.decline(clientCorrelationId, "The payer's account is in " + account.getCurrency() + ", not " + currency);
        }
        BigDecimal available = account.getAvailableBalance();
        if (available == null || available.compareTo(amount) < 0) {
            // the balance itself stays with the bank: the reason only says it is short
            return Answer.decline(clientCorrelationId, "Insufficient funds in the payer's account");
        }
        return Answer.approve(clientCorrelationId);
    }
}
