package org.mifos.connector.ams.onus;

import com.fasterxml.jackson.databind.JsonNode;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import org.mifos.connector.ams.fineract.FineractClient;
import org.mifos.connector.ams.fineract.FineractErrors;
import org.mifos.connector.ams.fineract.FineractRefusedException;
import org.mifos.connector.ams.properties.AmsLocalProperties;
import org.mifos.connector.ams.properties.Tenant;
import org.mifos.connector.ams.properties.TenantProperties;
import org.mifos.connector.ams.tenant.TenantNotExistException;
import org.mifos.connector.common.exception.PaymentHubError;
import org.mifos.connector.common.worker.CannotRetryException;
import org.mifos.connector.common.worker.TryAgainException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Pays a payee at the payer's own bank: one Fineract account transfer from the payer's savings account to the payee's,
 * in the payer's tenant (PHEE-486). Fineract books both legs in one transaction, and the payee may be at another branch
 * (office) of the bank.
 *
 * <p>
 * <b>Retries.</b> The transfer carries Fineract's {@code Idempotency-Key}. Fineract answers a repeated key from its
 * cache, failures included (checked on Fineract 1.12: a repeated 403 comes back with {@code x-served-from-cache}). So:
 * <ul>
 * <li>a lost response on a transfer that posted is answered, on retry, with the cached success: nothing posts
 * twice;</li>
 * <li>a business refusal is final, and a retry gets the same refusal;</li>
 * <li>a concurrency conflict ({@code error.msg.platform.service.query.conflict}) posted nothing, but its key would
 * replay the conflict forever. The transfer is then tried again under the next key of a fixed sequence:
 * {@code <transactionId>}, {@code <transactionId>#2}, ... A later attempt walks the same sequence: cached conflicts
 * pass quickly, and a cached success stops it, so a transfer that posted under any key is never posted again.</li>
 * </ul>
 *
 * <p>
 * <b>Refusals</b> (returned, never thrown, nothing posted): the payee isn't a customer, the payer has no account, the
 * same account on both sides, an inactive account, a currency mismatch, an amount that isn't positive or has too many
 * decimals, and Fineract's domain refusals (insufficient balance, an inactive or blocked account, request validation).
 * A payee who isn't a customer is the off-us case: {@link Result#offUsAllowed()} is false for a closed-loop bank
 * ({@code ams.local.tenants[].closed-loop}), which pays only its own customers.
 *
 * <p>
 * Everything else (Fineract unreachable or timing out, a 5xx, credentials or permissions, a command still being
 * processed) is thrown, so the Zeebe job is retried.
 */
public class OnUsTransferService {

    private static final int SAVINGS_ACCOUNT_TYPE = 2;
    private static final String DATE_FORMAT = "dd MMMM yyyy";

    private static final Logger logger = LoggerFactory.getLogger(OnUsTransferService.class);

    private final FineractClient fineract;
    private final AmsLocalProperties amsLocalProperties;
    private final TenantProperties tenantProperties;
    private final Clock clock;
    private final long conflictBackoffMs;

    public OnUsTransferService(FineractClient fineract, AmsLocalProperties amsLocalProperties, TenantProperties tenantProperties,
            Clock clock, long conflictBackoffMs) {
        this.fineract = fineract;
        this.amsLocalProperties = amsLocalProperties;
        this.tenantProperties = tenantProperties;
        this.clock = clock;
        this.conflictBackoffMs = conflictBackoffMs;
    }

    /**
     * The outcome: the Fineract transfer's ID, or why the payment can't be made. {@code offUsAllowed} is set only when
     * the payee isn't a customer of the payer's bank: whether the payer flow may send the payment through the switch.
     */
    public record Result(boolean failed, Long transferId, String errorCode, String errorInformation, Boolean offUsAllowed) {

        static Result paid(Long transferId) {
            return new Result(false, transferId, null, null, null);
        }

        static Result refused(PaymentHubError error, String information) {
            return new Result(true, null, error.getErrorCode(), information, null);
        }

        static Result notACustomer(String tenant, boolean closedLoop) {
            return new Result(true, null, PaymentHubError.PayeeNotFound.getErrorCode(),
                    closedLoop ? tenant + " pays only its own customers, and the payee is not one"
                            : "The payee is not a customer of " + tenant,
                    !closedLoop);
        }

        /**
         * The payee isn't a customer, and the payment is one that is paid only on-us (a CLOSEDLOOP bulk row, PHEE-486),
         * whatever the bank's own setting: it is refused, never sent through the switch.
         */
        static Result notACustomerOnUsOnly(String tenant, String paymentMode) {
            return new Result(true, null, PaymentHubError.PayeeNotFound.getErrorCode(),
                    "A " + paymentMode + " payment is paid only on-us, and the payee is not a customer of " + tenant, false);
        }
    }

    /** A party's savings account in the tenant, and where it sits. */
    record SavingsAccount(long savingsId, long clientId, long officeId, boolean active, String currency, int decimalPlaces) {
    }

    /** One side of the payment, as the channel request names it (e.g. MSISDN and the number). */
    public record Party(String idType, String id) {
    }

    public Result transfer(String tenant, Party payer, Party payee, BigDecimal amount, String currency, String transactionId) {
        Tenant tenantConfig = settings(tenant);
        SavingsAccount from = account(tenant, payer);
        if (from == null) {
            return Result.refused(PaymentHubError.PayerNotFound, "The payer has no account at " + tenant);
        }
        SavingsAccount to = account(tenant, payee);
        if (to == null) {
            return Result.notACustomer(tenant, tenantConfig.isClosedLoop());
        }
        if (from.savingsId() == to.savingsId()) {
            return Result.refused(PaymentHubError.SamePartiesError, "The payer and the payee are the same account");
        }
        if (!from.active() || !to.active()) {
            return Result.refused(PaymentHubError.InactiveAccountStatus,
                    (from.active() ? "The payee's" : "The payer's") + " account is not active");
        }
        if (!currency.equals(from.currency()) || !currency.equals(to.currency())) {
            return Result.refused(PaymentHubError.PayeeCurrencyInvalid, "The accounts don't both hold " + currency);
        }
        if (amount.signum() <= 0 || amount.stripTrailingZeros().scale() > from.decimalPlaces()) {
            return Result.refused(PaymentHubError.ExtValidationError,
                    "The amount must be positive with at most " + from.decimalPlaces() + " decimal places for " + currency);
        }

        Map<String, Object> body = Map.ofEntries(Map.entry("fromOfficeId", from.officeId()), Map.entry("fromClientId", from.clientId()),
                Map.entry("fromAccountType", SAVINGS_ACCOUNT_TYPE), Map.entry("fromAccountId", from.savingsId()),
                Map.entry("toOfficeId", to.officeId()), Map.entry("toClientId", to.clientId()),
                Map.entry("toAccountType", SAVINGS_ACCOUNT_TYPE), Map.entry("toAccountId", to.savingsId()),
                Map.entry("dateFormat", DATE_FORMAT), Map.entry("locale", "en"), Map.entry("transferDate", transferDate(tenantConfig)),
                Map.entry("transferAmount", amount.toPlainString()),
                Map.entry("transferDescription", "Payment Hub on-us payment " + transactionId));
        try {
            Long transferId = fineract.accountTransfer(tenant, body, transactionId, conflictBackoffMs);
            logger.debug("On-us transfer {} in {} is Fineract transfer {}", transactionId, tenant, transferId);
            return Result.paid(transferId);
        } catch (FineractRefusedException refusal) {
            logger.info("Fineract refused on-us transfer {}: {}", transactionId, refusal.error().code());
            return Result.refused(FineractErrors.isInsufficientBalance(refusal.error()) ? PaymentHubError.PayerInsufficientBalance
                    : PaymentHubError.ExtValidationError, refusal.error().message());
        }
    }

    @SuppressWarnings("checkstyle:AvoidHidingCauseException") // it says no more than ours
    private Tenant settings(String tenant) {
        if (amsLocalProperties.account().baseUrl() == null) {
            throw new CannotRetryException("ams.local.account.base-url is needed for on-us transfers");
        }
        try {
            return tenantProperties.getTenant(tenant);
        } catch (TenantNotExistException unknown) {
            throw new CannotRetryException("This connector has no settings for bank " + tenant);
        }
    }

    /**
     * Today in the tenant's zone ({@code ams.local.tenants[].timezone}; the clock's zone if unset): Fineract books by
     * it.
     */
    String transferDate(Tenant tenant) {
        ZoneId zone = tenant.getTimezone() == null || tenant.getTimezone().isBlank() ? clock.getZone() : ZoneId.of(tenant.getTimezone());
        return LocalDate.now(clock.withZone(zone)).format(DateTimeFormatter.ofPattern(DATE_FORMAT, Locale.ENGLISH));
    }

    /**
     * The party's savings account, or null if the tenant has no usable account for that identifier: no interop
     * identifier, one pointing at an account Fineract no longer has, or an account of a group, which has no client.
     */
    SavingsAccount account(String tenant, Party party) {
        Optional<JsonNode> found = fineract.accountId(tenant, party.idType(), party.id())
                .flatMap(id -> fineract.savingsAccount(tenant, id));
        if (found.isEmpty() || !found.get().hasNonNull("clientId")) {
            return null;
        }
        JsonNode savings = found.get();
        long clientId = savings.path("clientId").asLong();
        Long officeId = fineract.client(tenant, clientId).getOfficeId();
        if (officeId == null) {
            throw new TryAgainException("Fineract's answer about a client names no office");
        }
        return new SavingsAccount(savings.path("id").asLong(), clientId, officeId, savings.path("status").path("active").asBoolean(false),
                savings.path("currency").path("code").asText(null), savings.path("currency").path("decimalPlaces").asInt(2));
    }
}
