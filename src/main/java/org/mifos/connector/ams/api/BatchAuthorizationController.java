package org.mifos.connector.ams.api;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.annotation.PreDestroy;
import java.io.IOException;
import java.math.BigDecimal;
import java.time.Duration;
import org.apache.hc.core5.ssl.SSLContexts;
import org.json.JSONObject;
import org.mifos.connector.ams.authorization.BatchFundsCheck;
import org.mifos.connector.ams.fineract.FineractClient;
import org.mifos.connector.ams.tenant.TenantNotExistException;
import org.mifos.connector.common.ams.dto.InteropAccountDTO;
import org.mifos.connector.common.webclient.RestClients;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.task.ThreadPoolTaskExecutorBuilder;
import org.springframework.core.task.TaskRejectedException;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.util.StringUtils;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.client.RestClient;

/**
 * {@code POST /batches/{batchId}?command=authorize}: GovStack's getAuthorization() (GetAuthorizationRequest.yml), the
 * payer bank's funds check for a batch (PHEE-493). It answers 202, then calls back {@code X-CallbackURL} (or the spec's
 * {@code X-Callback-URL}) with {@code clientCorrelationId}, {@code status} Y/N and {@code reason}.
 *
 * <p>
 * The payer is resolved in the tenant named by {@code Platform-TenantId}. {@code payerIdentifier} is read as the type
 * in {@code payerIdentifierType} when the caller sends one (bulk-processor does), else as
 * {@code batch-authorization.payer-identifier-type}. Funds aren't held: a later debit can still find them gone.
 * </p>
 */
@RestController
class BatchAuthorizationController {

    private static final Logger logger = LoggerFactory.getLogger(BatchAuthorizationController.class);

    private static final int THREADS = 10;
    private static final int WAITING_CHECKS = 1000;

    private final FineractClient fineract;
    private final ObjectMapper json;
    private final String defaultPayerIdentifierType;
    private final RestClient callbacks = RestClients
            .builder(SSLContexts.createDefault(), true, Duration.ofSeconds(5), Duration.ofSeconds(10)).build();
    private final ThreadPoolTaskExecutor checks = new ThreadPoolTaskExecutorBuilder().corePoolSize(THREADS).maxPoolSize(THREADS)
            .queueCapacity(WAITING_CHECKS).threadNamePrefix("batch-authorization-").awaitTermination(true)
            .awaitTerminationPeriod(Duration.ofSeconds(30)).build();

    BatchAuthorizationController(@Qualifier("fineractForPaths") FineractClient fineract, ObjectMapper json,
            @Value("${batch-authorization.payer-identifier-type:MSISDN}") String defaultPayerIdentifierType) {
        this.fineract = fineract;
        this.json = json;
        this.defaultPayerIdentifierType = defaultPayerIdentifierType;
        checks.initialize();
    }

    @PreDestroy
    void finishChecks() {
        checks.shutdown();
    }

    /** Refuses the request with a 400 that names what is missing, else checks the payer after the answer. */
    @PostMapping("/batches/{batchId}")
    ResponseEntity<String> authorize(@PathVariable String batchId, @RequestParam(required = false) String command,
            @RequestHeader(name = "X-Client-Correlation-ID", required = false) String correlationId,
            @RequestHeader(name = "X-CallbackURL", required = false) String callbackUrl,
            @RequestHeader(name = "X-Callback-URL", required = false) String otherCallbackUrl,
            @RequestHeader(name = "Platform-TenantId", required = false) String tenant, @RequestBody(required = false) byte[] body) {
        JsonNode request = read(body);
        if (!request.isObject()) {
            return refused("the body must be a JSON object");
        }
        String callback = firstNonBlank(callbackUrl, otherCallbackUrl);
        String payer = text(request, "payerIdentifier");
        String currency = text(request, "currency");
        String amount = text(request, "amount");
        if (!"authorize".equals(command)) {
            return refused("command must be authorize");
        } else if (!StringUtils.hasText(correlationId)) {
            return refused("X-Client-Correlation-ID is required");
        } else if (!StringUtils.hasText(callback)) {
            return refused("X-CallbackURL is required");
        } else if (!StringUtils.hasText(tenant)) {
            return refused("Platform-TenantId is required");
        } else if (!StringUtils.hasText(payer) || !StringUtils.hasText(currency) || !StringUtils.hasText(amount)) {
            return refused("payerIdentifier, currency and amount are required");
        } else if (!isAmount(amount)) {
            return refused("amount must be a non-negative decimal");
        }
        String payerType = firstNonBlank(text(request, "payerIdentifierType"), defaultPayerIdentifierType);
        try {
            checks.execute(() -> {
                BatchFundsCheck.Answer answer = check(batchId, correlationId, tenant, payerType, payer, currency,
                        new BigDecimal(amount.trim()));
                logger.info("Batch {}: funds check answered {}", batchId, answer.status());
                send(batchId, callback, answer);
            });
        } catch (TaskRejectedException full) {
            logger.warn("Batch {}: not accepted, too many funds checks are waiting", batchId);
            return ResponseEntity.status(503).build();
        }
        logger.info("Batch {}: funds check requested in tenant {}", batchId, tenant);
        return ResponseEntity.accepted().build();
    }

    /** A check that fails is answered N too, so that the caller's batch doesn't wait for an answer that never comes. */
    private BatchFundsCheck.Answer check(String batchId, String correlationId, String tenant, String payerType, String payer,
            String currency, BigDecimal amount) {
        try {
            InteropAccountDTO account = fineract.accountId(tenant, payerType, payer).map(id -> fineract.account(tenant, id)).orElse(null);
            return BatchFundsCheck.decide(correlationId, account, currency, amount);
        } catch (TenantNotExistException unknownBank) {
            return BatchFundsCheck.decide(correlationId, null, currency, amount);
        } catch (RuntimeException failure) {
            logger.warn("Batch {}: the funds check failed: {}", batchId, failure.getClass().getSimpleName());
            return new BatchFundsCheck.Answer(correlationId, BatchFundsCheck.DECLINED,
                    "The payer's bank couldn't check the payer's account");
        }
    }

    private void send(String batchId, String callback, BatchFundsCheck.Answer answer) {
        try {
            // as bytes, because Spring writes an object to its debug log
            callbacks.post().uri(callback).contentType(MediaType.APPLICATION_JSON).body(json.writeValueAsBytes(answer)).retrieve()
                    .toBodilessEntity();
        } catch (JsonProcessingException | RuntimeException failure) {
            // the caller's job times out on no answer: logged, not retried; the message would hold the address
            logger.warn("Batch {}: the authorization callback failed: {}", batchId, failure.getClass().getSimpleName());
        }
    }

    /** An empty body counts as an object without fields. */
    private JsonNode read(byte[] body) {
        try {
            JsonNode request = json.readTree(body == null ? new byte[0] : body);
            return request.isMissingNode() ? json.createObjectNode() : request;
        } catch (IOException notJson) {
            return json.missingNode();
        }
    }

    private static ResponseEntity<String> refused(String problem) {
        return ResponseEntity.badRequest().contentType(MediaType.APPLICATION_JSON).body(new JSONObject().put("error", problem).toString());
    }

    private static String text(JsonNode node, String field) {
        JsonNode value = node.get(field);
        return value == null || value.isNull() ? null : value.asText();
    }

    private static boolean isAmount(String amount) {
        try {
            return new BigDecimal(amount.trim()).signum() >= 0;
        } catch (NumberFormatException notANumber) {
            return false;
        }
    }

    private static String firstNonBlank(String first, String second) {
        return StringUtils.hasText(first) ? first : second;
    }
}
