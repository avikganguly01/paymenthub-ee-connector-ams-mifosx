package org.mifos.connector.ams.onus;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import org.mifos.connector.ams.properties.AmsLocalProperties;
import org.mifos.connector.ams.properties.Tenant;
import org.mifos.connector.ams.properties.TenantProperties;
import org.mifos.connector.ams.tenant.TenantService;
import org.mifos.connector.common.exception.PaymentHubError;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestTemplate;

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
 * processed) is thrown as {@link OnUsTransferException}, whose message names no customer identifier, so the Zeebe job
 * is retried.
 */
public class OnUsTransferService {

    public static final String IDEMPOTENCY_KEY_HEADER = "Idempotency-Key";
    /** "true" on an answer that Fineract gave to this key before. */
    public static final String CACHED_HEADER = "x-served-from-cache";
    public static final String CONFLICT_CODE = "error.msg.platform.service.query.conflict";
    /** Keys tried per transfer: the conflicts behind them are transient, so a few are plenty. */
    public static final int MAX_KEYS = 6;
    private static final int SAVINGS_ACCOUNT_TYPE = 2;
    private static final String DATE_FORMAT = "dd MMMM yyyy";
    /** Fineract codes that are a business refusal of this payment, not a fault. */
    private static final List<String> REFUSAL_CODES = List.of("insufficient.account.balance", "not.active", "inactive", "blocked", "closed",
            "validation.msg.");
    private static final Set<Integer> REFUSAL_STATUSES = Set.of(HttpStatus.BAD_REQUEST.value(), HttpStatus.FORBIDDEN.value());

    private static final Logger logger = LoggerFactory.getLogger(OnUsTransferService.class);

    private final RestTemplate restTemplate;
    private final TenantService tenantService;
    private final AmsLocalProperties amsLocalProperties;
    private final ObjectMapper objectMapper;
    private final TenantProperties tenantProperties;
    private final Clock clock;
    private final long conflictBackoffMs;

    public OnUsTransferService(RestTemplate restTemplate, TenantService tenantService, AmsLocalProperties amsLocalProperties,
            ObjectMapper objectMapper, TenantProperties tenantProperties, Clock clock, long conflictBackoffMs) {
        this.restTemplate = restTemplate;
        this.tenantService = tenantService;
        this.amsLocalProperties = amsLocalProperties;
        this.objectMapper = objectMapper;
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

    /** A fault the job should be retried for. Its message never carries a customer identifier. */
    public static class OnUsTransferException extends RuntimeException {

        private static final long serialVersionUID = 1L;

        OnUsTransferException(String message, Throwable cause) {
            super(message, cause);
        }
    }

    /** A party's savings account in the tenant, and where it sits. */
    record SavingsAccount(long savingsId, long clientId, long officeId, boolean active, String currency, int decimalPlaces) {
    }

    /** One side of the payment, as the channel request names it (e.g. MSISDN and the number). */
    public record Party(String idType, String id) {
    }

    public Result transfer(String tenant, Party payer, Party payee, BigDecimal amount, String currency, String transactionId) {
        Tenant tenantConfig = tenantProperties.getTenant(tenant);
        SavingsAccount from = account(tenant, payer, "payer", transactionId);
        if (from == null) {
            return Result.refused(PaymentHubError.PayerNotFound, "The payer has no account at " + tenant);
        }
        SavingsAccount to = account(tenant, payee, "payee", transactionId);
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
        for (int attempt = 1; attempt <= MAX_KEYS; attempt++) {
            HttpHeaders headers = headers(tenant);
            headers.set(IDEMPOTENCY_KEY_HEADER, idempotencyKey(transactionId, attempt));
            try {
                JsonNode response = restTemplate
                        .exchange(url("/accounttransfers"), HttpMethod.POST, new HttpEntity<>(body, headers), JsonNode.class).getBody();
                Long transferId = response == null || response.path("resourceId").isMissingNode() ? null
                        : response.path("resourceId").asLong();
                logger.debug("On-us transfer {} in {}: savings {} -> {} (office {} -> {}), Fineract transfer {}, key attempt {}",
                        transactionId, tenant, from.savingsId(), to.savingsId(), from.officeId(), to.officeId(), transferId, attempt);
                return Result.paid(transferId);
            } catch (HttpClientErrorException e) {
                FineractError error = fineractError(e);
                if (e.getStatusCode().value() == HttpStatus.CONFLICT.value() && CONFLICT_CODE.equals(error.code())) {
                    logger.info("On-us transfer {} met a Fineract conflict (key attempt {}); trying the next key", transactionId, attempt);
                    pauseUnlessCached(e);
                    continue;
                }
                if (isRefusal(e, error)) {
                    logger.info("Fineract refused on-us transfer {}: {}", transactionId, error.code());
                    PaymentHubError reason = error.code().contains("insufficient.account.balance")
                            ? PaymentHubError.PayerInsufficientBalance
                            : PaymentHubError.ExtValidationError;
                    return Result.refused(reason, error.message());
                }
                throw new OnUsTransferException(
                        "Fineract answered " + e.getStatusCode().value() + " " + error.code() + " to on-us transfer " + transactionId, e);
            } catch (RestClientException e) {
                throw new OnUsTransferException(
                        "Fineract unreachable for on-us transfer " + transactionId + ": " + e.getClass().getSimpleName(), e);
            }
        }
        throw new OnUsTransferException("On-us transfer " + transactionId + " met Fineract conflicts under " + MAX_KEYS + " keys", null);
    }

    /** The key for the try after {@code attempt - 1} conflicts. */
    public static String idempotencyKey(String transactionId, int attempt) {
        return attempt == 1 ? transactionId : transactionId + "#" + attempt;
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
     * identifier, or one pointing at an account or client Fineract no longer has.
     */
    SavingsAccount account(String tenant, Party party, String role, String transactionId) {
        HttpHeaders headers = headers(tenant);
        try {
            String externalId = get("/interoperation/parties/{type}/{id}", headers, party.idType(), party.id()).path("accountId")
                    .asText(null);
            if (externalId == null || externalId.isBlank()) {
                return null;
            }
            JsonNode savings = get("/savingsaccounts/external-id/{id}", headers, externalId);
            long clientId = savings.path("clientId").asLong();
            JsonNode client = get("/clients/{id}", headers, clientId);
            return new SavingsAccount(savings.path("id").asLong(), clientId, client.path("officeId").asLong(),
                    savings.path("status").path("active").asBoolean(false), savings.path("currency").path("code").asText(null),
                    savings.path("currency").path("decimalPlaces").asInt(2));
        } catch (HttpClientErrorException.NotFound e) {
            return null;
        } catch (RestClientException e) {
            throw new OnUsTransferException("Looking up the " + role + " for on-us transfer " + transactionId + " failed: "
                    + (e instanceof HttpClientErrorException h ? String.valueOf(h.getStatusCode().value()) : e.getClass().getSimpleName()),
                    e);
        }
    }

    private JsonNode get(String path, HttpHeaders headers, Object... uriVariables) {
        return restTemplate.exchange(url(path), HttpMethod.GET, new HttpEntity<>(headers), JsonNode.class, uriVariables).getBody();
    }

    record FineractError(String code, String message) {
    }

    private FineractError fineractError(HttpClientErrorException e) {
        try {
            JsonNode error = objectMapper.readTree(e.getResponseBodyAsString());
            JsonNode first = error.path("errors").path(0);
            return new FineractError(
                    first.path("userMessageGlobalisationCode").asText(error.path("userMessageGlobalisationCode").asText(null)),
                    first.path("defaultUserMessage").asText(error.path("defaultUserMessage").asText(e.getStatusText())));
        } catch (Exception parse) {
            return new FineractError(null, e.getStatusText());
        }
    }

    /** 400 or 403 with a code that is about this payment, not about our credentials or Fineract itself. */
    private static boolean isRefusal(HttpClientErrorException e, FineractError error) {
        return REFUSAL_STATUSES.contains(e.getStatusCode().value()) && error.code() != null && !error.code().contains("not.authorized")
                && REFUSAL_CODES.stream().anyMatch(error.code()::contains);
    }

    /**
     * A fresh conflict means another posting to the account is in progress: wait a moment. A cached one needs no wait.
     */
    private void pauseUnlessCached(HttpClientErrorException e) {
        HttpHeaders headers = e.getResponseHeaders();
        if (headers != null && "true".equalsIgnoreCase(headers.getFirst(CACHED_HEADER))) {
            return;
        }
        try {
            Thread.sleep(conflictBackoffMs);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new OnUsTransferException("Interrupted while waiting to retry an on-us transfer", interrupted);
        }
    }

    private HttpHeaders headers(String tenant) {
        HttpHeaders headers = new HttpHeaders();
        tenantService.getHeaders(tenant).forEach((name, value) -> headers.set(name, String.valueOf(value)));
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.setAccept(List.of(MediaType.APPLICATION_JSON));
        return headers;
    }

    private String url(String path) {
        AmsLocalProperties.Account account = amsLocalProperties.account();
        if (account.host() == null || account.baseUrl() == null) {
            throw new IllegalStateException("ams.local.account.host and ams.local.account.base-url are needed for on-us transfers");
        }
        return account.host() + account.baseUrl() + path;
    }
}
