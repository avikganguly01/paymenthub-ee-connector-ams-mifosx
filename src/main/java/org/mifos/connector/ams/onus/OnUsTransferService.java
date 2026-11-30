package org.mifos.connector.ams.onus;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.Locale;
import java.util.Map;
import org.mifos.connector.ams.properties.AmsLocalProperties;
import org.mifos.connector.ams.properties.TenantProperties;
import org.mifos.connector.ams.tenant.TenantService;
import org.mifos.connector.common.exception.PaymentHubError;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.RestTemplate;

/**
 * Pays a payee at the payer's own bank: one Fineract account transfer from the payer's savings account to the payee's,
 * in the payer's tenant (PHEE-488). Fineract books both legs in one transaction, and the payees may
 * be at other branches (offices) of the bank.
 *
 * <p>
 * Safe to retry: the transfer carries Fineract's {@code Idempotency-Key}, set to the payment's transaction ID, so a
 * repeat of the same payment is answered from Fineract's cache instead of posting again.
 *
 * <p>
 * A payee who isn't a customer of the payer's bank is the off-us case: the result says so with
 * {@link Result#offUsAllowed()}, which is false for a closed-loop bank ({@code ams.local.tenants[].closed-loop}): it
 * pays only its own customers, so the payment is refused rather than sent through the switch.
 *
 * <p>
 * A payee or payer that can't be paid (not found, inactive, wrong currency, not enough balance) is a business failure:
 * it's returned, not thrown, and nothing is posted. Anything else (Fineract unreachable, a 5xx) is thrown, so the Zeebe
 * job is retried.
 */
@Component
public class OnUsTransferService {

    static final String IDEMPOTENCY_KEY_HEADER = "Idempotency-Key";
    private static final int SAVINGS_ACCOUNT_TYPE = 2;
    private static final String DATE_FORMAT = "dd MMMM yyyy";

    private static final Logger logger = LoggerFactory.getLogger(OnUsTransferService.class);

    private final RestTemplate restTemplate;
    private final TenantService tenantService;
    private final AmsLocalProperties amsLocalProperties;
    private final ObjectMapper objectMapper;
    private final TenantProperties tenantProperties;
    /** The transfer date's clock: the pod's zone, as the other workers' dates use. */
    private final Clock clock;

    @org.springframework.beans.factory.annotation.Autowired
    public OnUsTransferService(RestTemplate restTemplate, TenantService tenantService, AmsLocalProperties amsLocalProperties,
            ObjectMapper objectMapper, TenantProperties tenantProperties) {
        this(restTemplate, tenantService, amsLocalProperties, objectMapper, tenantProperties, Clock.system(ZoneId.systemDefault()));
    }

    OnUsTransferService(RestTemplate restTemplate, TenantService tenantService, AmsLocalProperties amsLocalProperties,
            ObjectMapper objectMapper, TenantProperties tenantProperties, Clock clock) {
        this.restTemplate = restTemplate;
        this.tenantService = tenantService;
        this.amsLocalProperties = amsLocalProperties;
        this.objectMapper = objectMapper;
        this.tenantProperties = tenantProperties;
        this.clock = clock;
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
    }

    /** A party's savings account in the tenant, and where it sits. */
    record SavingsAccount(long savingsId, long clientId, long officeId, boolean active, String currency) {
    }

    /** One side of the payment, as the channel request names it (e.g. MSISDN and the number). */
    public record Party(String idType, String id) {
    }

    public Result transfer(String tenant, Party payer, Party payee, BigDecimal amount, String currency, String transactionId) {
        SavingsAccount from = account(tenant, payer);
        if (from == null) {
            return Result.refused(PaymentHubError.PayerNotFound, "The payer has no account at " + tenant);
        }
        SavingsAccount to = account(tenant, payee);
        if (to == null) {
            return Result.notACustomer(tenant, tenantProperties.getTenant(tenant).isClosedLoop());
        }
        if (from.savingsId() == to.savingsId()) {
            return Result.refused(PaymentHubError.SamePartiesError, "The payer and the payee are the same account");
        }
        if (!from.active() || !to.active()) {
            return Result.refused(PaymentHubError.InactiveAccountStatus,
                    (from.active() ? "The payee's" : "The payer's") + " account is not active");
        }
        if (currency != null && (!currency.equals(from.currency()) || !currency.equals(to.currency()))) {
            return Result.refused(PaymentHubError.PayeeCurrencyInvalid, "The accounts don't hold " + currency);
        }

        Map<String, Object> body = Map.ofEntries(Map.entry("fromOfficeId", from.officeId()), Map.entry("fromClientId", from.clientId()),
                Map.entry("fromAccountType", SAVINGS_ACCOUNT_TYPE), Map.entry("fromAccountId", from.savingsId()),
                Map.entry("toOfficeId", to.officeId()), Map.entry("toClientId", to.clientId()),
                Map.entry("toAccountType", SAVINGS_ACCOUNT_TYPE), Map.entry("toAccountId", to.savingsId()),
                Map.entry("dateFormat", DATE_FORMAT), Map.entry("locale", "en"),
                Map.entry("transferDate", LocalDate.now(clock).format(DateTimeFormatter.ofPattern(DATE_FORMAT, Locale.ENGLISH))),
                Map.entry("transferAmount", amount.toPlainString()),
                Map.entry("transferDescription", "Payment Hub on-us payment " + transactionId));
        HttpHeaders headers = headers(tenant);
        headers.set(IDEMPOTENCY_KEY_HEADER, transactionId);
        try {
            JsonNode response = restTemplate
                    .exchange(url("/accounttransfers"), HttpMethod.POST, new HttpEntity<>(body, headers), JsonNode.class).getBody();
            Long transferId = response == null || response.path("resourceId").isMissingNode() ? null : response.path("resourceId").asLong();
            logger.info("On-us transfer {} in {}: savings {} -> {} (office {} -> {}), Fineract transfer {}", transactionId, tenant,
                    from.savingsId(), to.savingsId(), from.officeId(), to.officeId(), transferId);
            return Result.paid(transferId);
        } catch (HttpClientErrorException e) {
            return refusedByFineract(e);
        }
    }

    /** The party's savings account, or null if the tenant has no account for that identifier. */
    SavingsAccount account(String tenant, Party party) {
        HttpHeaders headers = headers(tenant);
        String externalId;
        try {
            externalId = get(tenant, "/interoperation/parties/" + party.idType() + "/" + party.id(), headers).path("accountId")
                    .asText(null);
        } catch (HttpClientErrorException.NotFound e) {
            return null;
        }
        if (externalId == null) {
            return null;
        }
        JsonNode savings = get(tenant, "/savingsaccounts/external-id/" + externalId, headers);
        long clientId = savings.path("clientId").asLong();
        JsonNode client = get(tenant, "/clients/" + clientId, headers);
        return new SavingsAccount(savings.path("id").asLong(), clientId, client.path("officeId").asLong(),
                savings.path("status").path("active").asBoolean(false), savings.path("currency").path("code").asText(null));
    }

    private JsonNode get(String tenant, String path, HttpHeaders headers) {
        return restTemplate.exchange(url(path), HttpMethod.GET, new HttpEntity<>(headers), JsonNode.class).getBody();
    }

    private Result refusedByFineract(HttpClientErrorException e) {
        String code = null;
        String message = e.getStatusText();
        try {
            JsonNode error = objectMapper.readTree(e.getResponseBodyAsString());
            JsonNode first = error.path("errors").path(0);
            code = first.path("userMessageGlobalisationCode").asText(error.path("userMessageGlobalisationCode").asText(null));
            message = first.path("defaultUserMessage").asText(error.path("defaultUserMessage").asText(message));
        } catch (Exception parse) {
            logger.debug("Fineract error body isn't JSON: {}", e.getResponseBodyAsString());
        }
        PaymentHubError error = code != null && code.contains("insufficient.account.balance") ? PaymentHubError.PayerInsufficientBalance
                : PaymentHubError.ExtValidationError;
        logger.warn("Fineract refused an on-us transfer ({}): {} {}", e.getStatusCode(), code, message);
        return Result.refused(error, message);
    }

    private HttpHeaders headers(String tenant) {
        HttpHeaders headers = new HttpHeaders();
        tenantService.getHeaders(tenant).forEach((name, value) -> headers.set(name, String.valueOf(value)));
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.setAccept(java.util.List.of(MediaType.APPLICATION_JSON));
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
