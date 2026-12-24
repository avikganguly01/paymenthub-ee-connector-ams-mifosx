package org.mifos.connector.ams.authorization;

import static org.mifos.connector.ams.zeebe.ZeebeVariables.EXTERNAL_ACCOUNT_ID;
import static org.mifos.connector.ams.zeebe.ZeebeVariables.PARTY_ID;
import static org.mifos.connector.ams.zeebe.ZeebeVariables.PARTY_ID_TYPE;
import static org.mifos.connector.ams.zeebe.ZeebeVariables.TENANT_ID;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.math.BigDecimal;
import java.time.Duration;
import org.apache.camel.Exchange;
import org.apache.camel.builder.RouteBuilder;
import org.apache.camel.model.dataformat.JsonLibrary;
import org.mifos.connector.ams.interop.AmsService;
import org.mifos.connector.common.ams.dto.InteropAccountDTO;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.http.client.ClientHttpRequestFactoryBuilder;
import org.springframework.boot.web.client.RestTemplateBuilder;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestTemplate;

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
@Component
public class BatchAuthorizationRouteBuilder extends RouteBuilder {

    private static final Logger LOG = LoggerFactory.getLogger(BatchAuthorizationRouteBuilder.class);

    static final String CORRELATION_ID = "batchAuthCorrelationId";
    static final String CALLBACK_URL = "batchAuthCallbackUrl";
    static final String CURRENCY = "batchAuthCurrency";
    static final String AMOUNT = "batchAuthAmount";
    static final String BATCH_ID = "batchAuthBatchId";

    @Autowired(required = false)
    private AmsService amsService;
    @Autowired
    private ObjectMapper objectMapper;

    @Value("${batch-authorization.payer-identifier-type:MSISDN}")
    private String defaultPayerIdentifierType;

    private final RestTemplate callbacks;

    public BatchAuthorizationRouteBuilder(RestTemplateBuilder builder) {
        // named, because Spring Boot would now choose HttpClient 5, which sends a request again by itself
        this.callbacks = builder.requestFactoryBuilder(ClientHttpRequestFactoryBuilder.reactor()).connectTimeout(Duration.ofSeconds(5))
                .readTimeout(Duration.ofSeconds(10)).build();
    }

    @Override
    public void configure() {
        from("rest:POST:/batches/{batchId}").id("batch-authorization").process(this::accept).choice()
                .when(exchangeProperty(CORRELATION_ID).isNotNull()).wireTap("direct:batch-authorization-check").end().end();

        // a failed lookup or read is answered N, so the caller's batch doesn't wait for an answer that never comes
        from("direct:batch-authorization-check").id("batch-authorization-check").doTry().to("direct:batch-authorization-funds")
                .doCatch(Exception.class).process(e -> {
                    Exception failure = e.getProperty(Exchange.EXCEPTION_CAUGHT, Exception.class);
                    LOG.warn("Batch {}: the funds check failed: {}", e.getProperty(BATCH_ID), failure.getClass().getSimpleName());
                    send(e, new BatchFundsCheck.Answer(e.getProperty(CORRELATION_ID, String.class), BatchFundsCheck.DECLINED,
                            "The payer's bank couldn't check the payer's account"));
                }).end();

        from("direct:batch-authorization-funds").id("batch-authorization-funds").to("direct:get-external-account").choice()
                .when(e -> e.getProperty(EXTERNAL_ACCOUNT_ID) == null).process(e -> answer(e, null)).otherwise()
                .process(e -> amsService.getSavingsAccount(e)).unmarshal().json(JsonLibrary.Jackson, InteropAccountDTO.class)
                .process(e -> answer(e, e.getIn().getBody(InteropAccountDTO.class))).end();
    }

    /** Validates the request: 400 naming what is missing, else 202 with the properties the check needs. */
    void accept(Exchange e) throws Exception {
        String batchId = e.getIn().getHeader("batchId", String.class);
        String command = e.getIn().getHeader("command", String.class);
        String correlationId = e.getIn().getHeader("X-Client-Correlation-ID", String.class);
        String callbackUrl = firstNonBlank(e.getIn().getHeader("X-CallbackURL", String.class),
                e.getIn().getHeader("X-Callback-URL", String.class));
        String tenant = e.getIn().getHeader("Platform-TenantId", String.class);
        String body = e.getIn().getBody(String.class);
        JsonNode request;
        try {
            request = body == null || body.isBlank() ? objectMapper.createObjectNode() : objectMapper.readTree(body);
        } catch (JsonProcessingException notJson) {
            // a caller that sent XML or nothing usable gets a 400, not a 500 (seen with bulk-processor's default)
            request = null;
        }
        if (request == null || !request.isObject()) {
            e.getIn().removeHeaders("*");
            e.getIn().setHeader(Exchange.HTTP_RESPONSE_CODE, 400);
            e.getIn().setHeader(Exchange.CONTENT_TYPE, "application/json");
            e.getIn().setBody(objectMapper.createObjectNode().put("error", "the body must be a JSON object").toString());
            return;
        }
        String payer = text(request, "payerIdentifier");
        String currency = text(request, "currency");
        String amount = text(request, "amount");

        String problem = null;
        if (!"authorize".equals(command)) {
            problem = "command must be authorize";
        } else if (isBlank(correlationId)) {
            problem = "X-Client-Correlation-ID is required";
        } else if (isBlank(callbackUrl)) {
            problem = "X-CallbackURL is required";
        } else if (isBlank(tenant)) {
            problem = "Platform-TenantId is required";
        } else if (isBlank(payer) || isBlank(currency) || isBlank(amount)) {
            problem = "payerIdentifier, currency and amount are required";
        } else if (!isAmount(amount)) {
            problem = "amount must be a non-negative decimal";
        }
        e.getIn().removeHeaders("*");
        if (problem != null) {
            e.getIn().setHeader(Exchange.HTTP_RESPONSE_CODE, 400);
            e.getIn().setHeader(Exchange.CONTENT_TYPE, "application/json");
            e.getIn().setBody(objectMapper.createObjectNode().put("error", problem).toString());
            return;
        }
        String payerType = firstNonBlank(text(request, "payerIdentifierType"), defaultPayerIdentifierType);
        e.setProperty(CORRELATION_ID, correlationId);
        e.setProperty(CALLBACK_URL, callbackUrl);
        e.setProperty(CURRENCY, currency);
        e.setProperty(AMOUNT, new BigDecimal(amount.trim()));
        e.setProperty(BATCH_ID, batchId);
        e.setProperty(TENANT_ID, tenant);
        e.setProperty(PARTY_ID_TYPE, payerType);
        e.setProperty(PARTY_ID, payer);
        LOG.info("Batch {}: funds check requested in tenant {}", batchId, tenant);
        e.getIn().setHeader(Exchange.HTTP_RESPONSE_CODE, 202);
        e.getIn().setBody("");
    }

    private void answer(Exchange e, InteropAccountDTO account) {
        BatchFundsCheck.Answer answer = BatchFundsCheck.decide(e.getProperty(CORRELATION_ID, String.class), account,
                e.getProperty(CURRENCY, String.class), e.getProperty(AMOUNT, BigDecimal.class));
        LOG.info("Batch {}: funds check answered {}", e.getProperty(BATCH_ID), answer.status());
        send(e, answer);
    }

    void send(Exchange e, BatchFundsCheck.Answer answer) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        try {
            callbacks.postForEntity(e.getProperty(CALLBACK_URL, String.class), new HttpEntity<>(answer, headers), Void.class);
        } catch (Exception failure) {
            // the caller's job times out on no answer: logged, not retried
            LOG.warn("Batch {}: the authorization callback failed: {}", e.getProperty(BATCH_ID), failure.getMessage());
        }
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

    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }

    private static String firstNonBlank(String first, String second) {
        return isBlank(first) ? second : first;
    }
}
