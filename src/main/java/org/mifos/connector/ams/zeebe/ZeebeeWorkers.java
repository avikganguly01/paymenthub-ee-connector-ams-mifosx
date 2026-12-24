package org.mifos.connector.ams.zeebe;

import static org.mifos.connector.ams.camel.config.CamelProperties.QUOTE_AMOUNT_TYPE;
import static org.mifos.connector.ams.camel.config.CamelProperties.TRANSACTION_ROLE;
import static org.mifos.connector.ams.camel.config.CamelProperties.X_CALLBACKURL;
import static org.mifos.connector.ams.camel.config.CamelProperties.ZEEBE_JOB_KEY;
import static org.mifos.connector.ams.zeebe.ZeebeUtil.zeebeVariablesToCamelProperties;
import static org.mifos.connector.ams.zeebe.ZeebeVariables.ACCOUNT;
import static org.mifos.connector.ams.zeebe.ZeebeVariables.ACCOUNT_CURRENCY;
import static org.mifos.connector.ams.zeebe.ZeebeVariables.ACCOUNT_HOLDING_INSTITUTION_ID;
import static org.mifos.connector.ams.zeebe.ZeebeVariables.ACCOUNT_IDENTIFIER;
import static org.mifos.connector.ams.zeebe.ZeebeVariables.ACCOUNT_NUMBER;
import static org.mifos.connector.ams.zeebe.ZeebeVariables.ACTION_FAILURE_MAP;
import static org.mifos.connector.ams.zeebe.ZeebeVariables.CALLBACK_SUCCESS;
import static org.mifos.connector.ams.zeebe.ZeebeVariables.CHANNEL_REQUEST;
import static org.mifos.connector.ams.zeebe.ZeebeVariables.FINERACT_RESPONSE_BODY;
import static org.mifos.connector.ams.zeebe.ZeebeVariables.INTEROP_REGISTRATION_FAILED;
import static org.mifos.connector.ams.zeebe.ZeebeVariables.LOCAL_QUOTE_FAILED;
import static org.mifos.connector.ams.zeebe.ZeebeVariables.LOCAL_QUOTE_RESPONSE;
import static org.mifos.connector.ams.zeebe.ZeebeVariables.PARTY_ID;
import static org.mifos.connector.ams.zeebe.ZeebeVariables.PARTY_ID_TYPE;
import static org.mifos.connector.ams.zeebe.ZeebeVariables.PAYEE_PARTY_RESPONSE;
import static org.mifos.connector.ams.zeebe.ZeebeVariables.QUOTE_FAILED;
import static org.mifos.connector.ams.zeebe.ZeebeVariables.QUOTE_SWITCH_REQUEST;
import static org.mifos.connector.ams.zeebe.ZeebeVariables.TENANT_ID;
import static org.mifos.connector.ams.zeebe.ZeebeVariables.TRANSACTION_ID;
import static org.mifos.connector.common.ams.dto.TransferActionType.CREATE;
import static org.mifos.connector.common.ams.dto.TransferActionType.PREPARE;
import static org.mifos.connector.common.ams.dto.TransferActionType.RELEASE;
import static org.mifos.connector.common.worker.StepHandler.moneyStep;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.camunda.zeebe.client.ZeebeClient;
import io.camunda.zeebe.client.api.response.ActivatedJob;
import jakarta.annotation.PostConstruct;
import java.math.BigDecimal;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.apache.camel.CamelContext;
import org.apache.camel.Exchange;
import org.apache.camel.ProducerTemplate;
import org.apache.camel.support.DefaultExchange;
import org.json.JSONObject;
import org.mifos.connector.ams.onus.OnUsTransferJob;
import org.mifos.connector.ams.properties.AmsLocalProperties;
import org.mifos.connector.ams.properties.TenantProperties;
import org.mifos.connector.ams.properties.ZeebeProperties;
import org.mifos.connector.ams.transfer.PayeeFunds;
import org.mifos.connector.ams.transfer.PayerFunds;
import org.mifos.connector.ams.transfer.TransferResult;
import org.mifos.connector.common.ams.dto.QuoteFspResponseDTO;
import org.mifos.connector.common.ams.dto.TransferActionType;
import org.mifos.connector.common.channel.dto.TransactionChannelRequestDTO;
import org.mifos.connector.common.gsma.dto.GsmaTransfer;
import org.mifos.connector.common.mojaloop.dto.FspMoneyData;
import org.mifos.connector.common.mojaloop.dto.MoneyData;
import org.mifos.connector.common.mojaloop.dto.Party;
import org.mifos.connector.common.mojaloop.dto.PartyIdInfo;
import org.mifos.connector.common.mojaloop.dto.QuoteSwitchRequestDTO;
import org.mifos.connector.common.mojaloop.dto.TransactionType;
import org.mifos.connector.common.mojaloop.type.AmountType;
import org.mifos.connector.common.mojaloop.type.IdentifierType;
import org.mifos.connector.common.mojaloop.type.InitiatorType;
import org.mifos.connector.common.mojaloop.type.Scenario;
import org.mifos.connector.common.mojaloop.type.TransactionRole;
import org.mifos.connector.common.worker.Step;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

@Component
public class ZeebeeWorkers {

    public static final String WORKER_PARTY_LOOKUP_LOCAL = "party-lookup-local-";
    public static final String WORKER_PAYEE_COMMIT_TRANSFER = "payee-commit-transfer-";
    public static final String WORKER_PAYEE_QUOTE = "payee-quote-";
    public static final String WORKER_PAYER_LOCAL_QUOTE = "payer-local-quote-";
    public static final String WORKER_INTEROP_PARTY_REGISTRATION = "interop-party-registration-";
    public static final String WORKER_PAYEE_DEPOSIT_TRANSFER = "payee-deposit-transfer-";
    public static final String WORKER_PAYEE_LOAN_TRANSFER = "payee-loan-transfer-";
    public static final String WORKER_ACCOUNT_IDENTIFIER = "account-identifier-";
    public static final String WORKER_SEND_CALLBACK = "send-callback";
    public static final String WORKER_ONUS_TRANSFER = "onus-transfer-";

    /** The workers that setupWorkers opens once, and those it opens for each bank. All share the client's threads. */
    private static final int WORKERS = 4;
    private static final int WORKERS_PER_BANK = 9;

    private Logger logger = LoggerFactory.getLogger(this.getClass());

    @Autowired(required = false)
    private ZeebeClient zeebeClient;

    @Autowired
    private ProducerTemplate producerTemplate;

    @Autowired
    private CamelContext camelContext;

    @Autowired
    private ZeebeUtil zeebeUtil;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private TenantProperties tenantProperties;

    @Autowired
    private AmsLocalProperties amsLocalProperties;

    @Autowired
    private ZeebeProperties zeebeProperties;

    /** Absent with Fineract CN, which has no on-us transfer. */
    @Autowired(required = false)
    private OnUsTransferJob onUsTransferJob;

    @Autowired
    private PayerFunds payerFunds;

    @Autowired
    private PayeeFunds payeeFunds;

    @Autowired
    private TransferResult transferResult;

    @Value("#{'${dfspids}'.split(',')}")
    private List<String> dfspids;

    // Kept as @Value: the value can be a SpEL expression (see the commented-out block in application.yml)
    // and only @Value evaluates those. Null if it isn't set.
    @Value("${zeebe.client.evenly-allocated-max-jobs}")
    private Integer workerMaxJobs;

    @Value("${interop-party-registration.enabled}")
    private boolean interopPartyRegistrationEnabled;

    @PostConstruct
    public void setupWorkers() {
        if (zeebeProperties.enabled()) {
            if (workerMaxJobs == null) {
                // a job's time starts when it is fetched, so no more jobs are fetched than there are threads
                workerMaxJobs = Math.max(zeebeProperties.client().maxExecutionThreads() / (WORKERS + WORKERS_PER_BANK * dfspids.size()), 1);
            }
            openTransfer("block-funds", PREPARE, payerFunds::hold);
            openTransfer("book-funds", CREATE, payerFunds::book);
            openTransfer("release-block", RELEASE, payerFunds::release);

            for (String dfspid : dfspids) {
                logger.info("DFSPID {}", dfspid);
                openTransfer(WORKER_PAYEE_COMMIT_TRANSFER + dfspid, CREATE, payeeFunds::commit);
                openMoneyStep(WORKER_PAYEE_DEPOSIT_TRANSFER + dfspid, CREATE, payeeFunds::deposit);
                openMoneyStep(WORKER_PAYEE_LOAN_TRANSFER + dfspid, CREATE, payeeFunds::repayLoan);

                logger.info("## generating " + WORKER_PAYER_LOCAL_QUOTE + "{} worker", dfspid);
                zeebeClient.newWorker().jobType(WORKER_PAYER_LOCAL_QUOTE + dfspid).handler((client, job) -> {
                    logWorkerDetails(job);
                    if (amsLocalProperties.enabled()) {
                        Map<String, Object> existingVariables = job.getVariablesAsMap();
                        TransactionChannelRequestDTO channelRequest = objectMapper
                                .readValue((String) existingVariables.get(CHANNEL_REQUEST), TransactionChannelRequestDTO.class);

                        Exchange ex = new DefaultExchange(camelContext);
                        zeebeVariablesToCamelProperties(existingVariables, ex, CHANNEL_REQUEST, TENANT_ID, TRANSACTION_ID);

                        ex.setProperty(PARTY_ID_TYPE, channelRequest.getPayer().getPartyIdInfo().getPartyIdType().name());
                        ex.setProperty(PARTY_ID, channelRequest.getPayer().getPartyIdInfo().getPartyIdentifier());
                        ex.setProperty(ZEEBE_JOB_KEY, job.getKey());
                        ex.setProperty(TRANSACTION_ROLE, TransactionRole.PAYER.name());
                        ex.setProperty(QUOTE_AMOUNT_TYPE, AmountType.SEND.name());
                        producerTemplate.send("direct:send-local-quote", ex);
                    } else {
                        Map<String, Object> variables = new HashMap<>();
                        variables.put(LOCAL_QUOTE_FAILED, false);
                        zeebeClient.newCompleteCommand(job.getKey()).variables(variables).send();
                    }
                }).name(WORKER_PAYER_LOCAL_QUOTE + dfspid).maxJobsActive(workerMaxJobs).open();

                logger.info("## generating " + WORKER_PAYEE_QUOTE + "{} worker", dfspid);
                zeebeClient.newWorker().jobType(WORKER_PAYEE_QUOTE + dfspid).handler((client, job) -> {
                    logWorkerDetails(job);
                    Map<String, Object> existingVariables = job.getVariablesAsMap();
                    QuoteSwitchRequestDTO quoteRequest = objectMapper.readValue((String) existingVariables.get(QUOTE_SWITCH_REQUEST),
                            QuoteSwitchRequestDTO.class);

                    if (amsLocalProperties.enabled()) {
                        TransactionChannelRequestDTO channelRequest = new TransactionChannelRequestDTO();
                        TransactionType transactionType = new TransactionType();
                        transactionType.setInitiator(TransactionRole.PAYEE);
                        transactionType.setInitiatorType(InitiatorType.CONSUMER);
                        transactionType.setScenario(Scenario.DEPOSIT);
                        channelRequest.setTransactionType(transactionType);
                        channelRequest.setAmountType(AmountType.RECEIVE);
                        MoneyData amount = new MoneyData(quoteRequest.getAmount().getAmount(), quoteRequest.getAmount().getCurrency());
                        channelRequest.setAmount(amount);

                        Exchange ex = new DefaultExchange(camelContext);
                        ex.setProperty(PARTY_ID, quoteRequest.getPayee().getPartyIdInfo().getPartyIdentifier());
                        ex.setProperty(PARTY_ID_TYPE, quoteRequest.getPayee().getPartyIdInfo().getPartyIdType());
                        ex.setProperty(TRANSACTION_ID, existingVariables.get(TRANSACTION_ID));
                        ex.setProperty(TENANT_ID, existingVariables.get(TENANT_ID));
                        ex.setProperty(TRANSACTION_ROLE, TransactionRole.PAYEE.name());
                        ex.setProperty(CHANNEL_REQUEST, objectMapper.writeValueAsString(channelRequest));
                        ex.setProperty(ZEEBE_JOB_KEY, job.getKey());
                        ex.setProperty(QUOTE_AMOUNT_TYPE, quoteRequest.getAmountType().name());
                        producerTemplate.send("direct:send-local-quote", ex);
                    } else {
                        Map<String, Object> variables = createFreeQuote(quoteRequest.getAmount().getCurrency());
                        variables.put(QUOTE_FAILED, false);
                        zeebeClient.newCompleteCommand(job.getKey()).variables(variables).send();
                    }
                }).name(WORKER_PAYEE_QUOTE + dfspid).maxJobsActive(workerMaxJobs).open();

                logger.info("## generating " + WORKER_PARTY_LOOKUP_LOCAL + "{} worker", dfspid);
                zeebeClient.newWorker().jobType(WORKER_PARTY_LOOKUP_LOCAL + dfspid).handler((client, job) -> {
                    logWorkerDetails(job);
                    Map<String, Object> existingVariables = job.getVariablesAsMap();
                    String partyIdType = (String) existingVariables.get(PARTY_ID_TYPE);
                    String partyId = (String) existingVariables.get(PARTY_ID);
                    String tenantId = (String) existingVariables.get(TENANT_ID); // payer
                    if (amsLocalProperties.enabled()) {
                        Exchange ex = new DefaultExchange(camelContext);
                        ex.setProperty(PARTY_ID_TYPE, partyIdType);
                        ex.setProperty(PARTY_ID, partyId);
                        ex.setProperty(ZEEBE_JOB_KEY, job.getKey());
                        Object payeeTenantId = existingVariables.get("payeeTenantId");
                        if (payeeTenantId == null) {
                            // retrying cannot supply a missing variable: raise an incident that names it
                            logger.error("Job {} ({}) has no payeeTenantId variable", job.getKey(), job.getType());
                            client.newFailCommand(job.getKey()).retries(0).errorMessage("Missing job variable payeeTenantId").send();
                            return;
                        }
                        if (dfspid.equalsIgnoreCase(payeeTenantId.toString())) {
                            ex.setProperty(TENANT_ID, existingVariables.get("payeeTenantId"));
                        } else {
                            ex.setProperty(TENANT_ID, tenantId);
                        }
                        ex.setProperty("payeeTenantId", existingVariables.get("payeeTenantId"));

                        producerTemplate.send("direct:get-party", ex);

                        /*
                         * payeeTenantId == dfspid => payee else payer
                         *
                         * a = payer tenant b = payee tenant
                         *
                         * debit -> greenbank credit -> greenbank
                         *
                         * PLATFORM-TENANT-ID -> PAYER/PAYEE
                         */
                    } else {
                        Map<String, Object> variables = new HashMap<>();
                        Party party = new Party(// only return fspId from configuration
                                new PartyIdInfo(IdentifierType.valueOf(partyIdType), partyId, null,
                                        tenantProperties.getTenant(tenantId).getFspId()),
                                null, null, null);

                        variables.put(PAYEE_PARTY_RESPONSE, objectMapper.writeValueAsString(party));
                        variables.put("payeeTenantId", existingVariables.get("payeeTenantId"));
                        client.newCompleteCommand(job.getKey()).variables(variables).send();
                    }
                }).name(WORKER_PARTY_LOOKUP_LOCAL + dfspid).maxJobsActive(workerMaxJobs).open();

                logger.info("## generating " + WORKER_INTEROP_PARTY_REGISTRATION + "{} worker", dfspid);
                zeebeClient.newWorker().jobType(WORKER_INTEROP_PARTY_REGISTRATION + dfspid).handler((client, job) -> {
                    logWorkerDetails(job);
                    Map<String, Object> existingVariables = job.getVariablesAsMap();

                    if (!interopPartyRegistrationEnabled) {
                        Map<String, Object> variables = new HashMap<>();
                        variables.put(ACCOUNT_CURRENCY, "USD");
                        variables.put(INTEROP_REGISTRATION_FAILED, false);
                        client.newCompleteCommand(job.getKey()).variables(variables).send();
                        logger.info("Interop disabled with variables {}", variables);
                        return;
                    }

                    if (amsLocalProperties.enabled()) {
                        Exchange ex = new DefaultExchange(camelContext);
                        ex.setProperty(PARTY_ID_TYPE, existingVariables.get(PARTY_ID_TYPE));
                        ex.setProperty(PARTY_ID, existingVariables.get(PARTY_ID));
                        ex.setProperty(ACCOUNT, existingVariables.get(ACCOUNT));
                        ex.setProperty(TENANT_ID, existingVariables.get(TENANT_ID));
                        ex.setProperty(ZEEBE_JOB_KEY, job.getKey());
                        producerTemplate.send("direct:register-party", ex);
                    } else {
                        Map<String, Object> variables = new HashMap<>();
                        variables.put(ACCOUNT_CURRENCY, "TZS");
                        client.newCompleteCommand(job.getKey()).variables(variables).send();
                    }
                }).name(WORKER_INTEROP_PARTY_REGISTRATION + dfspid).maxJobsActive(workerMaxJobs).open();

                if (onUsTransferJob != null) {
                    logger.info("## generating {}{} worker", WORKER_ONUS_TRANSFER, dfspid);
                    // no variables for a refusal: the transfer returns them itself
                    zeebeClient.newWorker().jobType(WORKER_ONUS_TRANSFER + dfspid).handler(moneyStep(onUsTransferJob::run, null))
                            .name(WORKER_ONUS_TRANSFER + dfspid).maxJobsActive(workerMaxJobs).open();
                }

                logger.info("## generating " + WORKER_ACCOUNT_IDENTIFIER + "{} worker", dfspid);
                zeebeClient.newWorker().jobType(WORKER_ACCOUNT_IDENTIFIER + dfspid).handler((client, job) -> {
                    logWorkerDetails(job);
                    Map<String, Object> existingVariables = job.getVariablesAsMap();
                    logger.debug("Exisiting variables {}", existingVariables);
                    String accountHoldingInstitutionId = (String) existingVariables.get(ACCOUNT_HOLDING_INSTITUTION_ID);
                    Exchange ex = new DefaultExchange(camelContext);
                    Map<String, Object> variables = job.getVariablesAsMap();
                    GsmaTransfer gsmaTransfer = objectMapper.readValue((String) variables.get(CHANNEL_REQUEST), GsmaTransfer.class);
                    logger.debug("GSMA Transfer Body:{}", gsmaTransfer);
                    String accountNo = gsmaTransfer.getPayee().get(0).getPartyIdIdentifier();
                    Exchange e = zeebeUtil.setAccountTypeAndNumber(ex, accountNo);
                    String transactionChannelRequestDTO = zeebeUtil.convertGsmaTransfertoTransactionChannel(gsmaTransfer,
                            e.getProperty(ACCOUNT_NUMBER));
                    logger.debug("Transaction Channel Request DTO:{}", transactionChannelRequestDTO);
                    logger.debug("Account Identifier:{}", ACCOUNT_IDENTIFIER);

                    ZeebeUtil.setZeebeVariables(e, variables, gsmaTransfer.getRequestDate(), accountHoldingInstitutionId,
                            transactionChannelRequestDTO);

                    zeebeClient.newCompleteCommand(job.getKey()).variables(variables).send();
                }).name(WORKER_ACCOUNT_IDENTIFIER + dfspid).maxJobsActive(workerMaxJobs).open();
            }

            // job type has no DFSP suffix, so register it once, not once per DFSP
            logger.info("## generating {} worker", WORKER_SEND_CALLBACK);
            zeebeClient.newWorker().jobType(WORKER_SEND_CALLBACK).handler((client, job) -> {
                logWorkerDetails(job);
                Map<String, Object> existingVariables = job.getVariablesAsMap();
                logger.debug("Exisiting variables {}", existingVariables);
                Exchange ex = new DefaultExchange(camelContext);
                Map<String, Object> variables = job.getVariablesAsMap();

                ex.setProperty(X_CALLBACKURL, existingVariables.get(X_CALLBACKURL));
                ex.setProperty(FINERACT_RESPONSE_BODY, existingVariables.get(FINERACT_RESPONSE_BODY));
                producerTemplate.send("direct:send-callback", ex);
                // callbackSent is unset when the route failed, e.g. no X-CallbackURL; report it like a failed
                // callback
                Object callbackSent = ex.getProperty("callbackSent");
                if (callbackSent == null) {
                    logger.error("send-callback failed for job {}: {}", job.getKey(),
                            ex.getException() != null ? ex.getException().getMessage() : "no callbackSent result");
                }
                variables.put(CALLBACK_SUCCESS, String.valueOf(Boolean.TRUE.equals(callbackSent)));
                zeebeClient.newCompleteCommand(job.getKey()).variables(variables).send();

            }).name(WORKER_SEND_CALLBACK).maxJobsActive(workerMaxJobs).open();
        }
    }

    /** A money step that is done at once without Fineract (ams.local.enabled=false). */
    private void openTransfer(String jobType, TransferActionType action, Step transfer) {
        openMoneyStep(jobType, action,
                amsLocalProperties.enabled() ? transfer : variables -> Map.of(ACTION_FAILURE_MAP.get(action.name()), false));
    }

    /** A money step in Fineract, or without it in the stub. */
    private void openMoneyStep(String jobType, TransferActionType action, Step step) {
        zeebeClient.newWorker().jobType(jobType).handler(moneyStep(step, variables -> transferResult.failed(variables, action)))
                .name(jobType).maxJobsActive(workerMaxJobs).open();
    }

    private void logWorkerDetails(ActivatedJob job) {
        JSONObject jsonJob = new JSONObject();
        jsonJob.put("bpmnProcessId", job.getBpmnProcessId());
        jsonJob.put("elementInstanceKey", job.getElementInstanceKey());
        jsonJob.put("jobKey", job.getKey());
        jsonJob.put("jobType", job.getType());
        jsonJob.put("workflowElementId", job.getElementId());
        jsonJob.put("workflowDefinitionVersion", job.getProcessDefinitionVersion());
        jsonJob.put("workflowKey", job.getProcessDefinitionKey());
        jsonJob.put("workflowInstanceKey", job.getProcessInstanceKey());
        logger.info("Job started: {}", jsonJob.toString(4));
    }

    private Map<String, Object> createFreeQuote(String currency) throws Exception {
        FspMoneyData fspFee = new FspMoneyData(BigDecimal.ZERO, currency);
        FspMoneyData fspCommission = new FspMoneyData(BigDecimal.ZERO, currency);

        QuoteFspResponseDTO response = new QuoteFspResponseDTO();
        response.setFspFee(fspFee);
        response.setFspCommission(fspCommission);

        Map<String, Object> variables = new HashMap<>();
        variables.put(LOCAL_QUOTE_RESPONSE, objectMapper.writeValueAsString(response));
        variables.put("fspFee", fspFee);
        variables.put("fspCommission", fspCommission);
        return variables;
    }
}
