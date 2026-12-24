package org.mifos.connector.ams.zeebe;

import static org.mifos.connector.ams.zeebe.ZeebeVariables.ACTION_FAILURE_MAP;
import static org.mifos.connector.common.ams.dto.TransferActionType.CREATE;
import static org.mifos.connector.common.ams.dto.TransferActionType.PREPARE;
import static org.mifos.connector.common.ams.dto.TransferActionType.RELEASE;
import static org.mifos.connector.common.worker.StepHandler.moneyStep;
import static org.mifos.connector.common.worker.StepHandler.step;

import io.camunda.zeebe.client.ZeebeClient;
import jakarta.annotation.PostConstruct;
import java.util.List;
import java.util.Map;
import java.util.function.UnaryOperator;
import org.mifos.connector.ams.onus.OnUsTransferJob;
import org.mifos.connector.ams.properties.AmsLocalProperties;
import org.mifos.connector.ams.properties.ZeebeProperties;
import org.mifos.connector.ams.switching.AccountIdentifiers;
import org.mifos.connector.ams.switching.Callbacks;
import org.mifos.connector.ams.switching.Parties;
import org.mifos.connector.ams.switching.Quotes;
import org.mifos.connector.ams.transfer.PayeeFunds;
import org.mifos.connector.ams.transfer.PayerFunds;
import org.mifos.connector.ams.transfer.TransferResult;
import org.mifos.connector.common.ams.dto.TransferActionType;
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

    @Autowired
    private Quotes quotes;

    @Autowired
    private Parties parties;

    @Autowired
    private AccountIdentifiers accountIdentifiers;

    @Autowired
    private Callbacks callbacks;

    @Value("#{'${dfspids}'.split(',')}")
    private List<String> dfspids;

    // Kept as @Value: the value can be a SpEL expression (see the commented-out block in application.yml)
    // and only @Value evaluates those. Null if it isn't set.
    @Value("${zeebe.client.evenly-allocated-max-jobs}")
    private Integer workerMaxJobs;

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

                openStep(WORKER_PAYER_LOCAL_QUOTE + dfspid, quotes::payer, quotes::payerFailed);
                openStep(WORKER_PAYEE_QUOTE + dfspid, quotes::payee, quotes::payeeFailed);
                openStep(WORKER_PARTY_LOOKUP_LOCAL + dfspid, variables -> parties.lookup(variables, dfspid), parties::lookupFailed);
                openStep(WORKER_INTEROP_PARTY_REGISTRATION + dfspid, parties::register, parties::registrationFailed);
                openStep(WORKER_ACCOUNT_IDENTIFIER + dfspid, accountIdentifiers::identify, null);

                if (onUsTransferJob != null) {
                    logger.info("## generating {}{} worker", WORKER_ONUS_TRANSFER, dfspid);
                    // no variables for a refusal: the transfer returns them itself
                    zeebeClient.newWorker().jobType(WORKER_ONUS_TRANSFER + dfspid).handler(moneyStep(onUsTransferJob::run, null))
                            .name(WORKER_ONUS_TRANSFER + dfspid).maxJobsActive(workerMaxJobs).open();
                }
            }

            // job type has no DFSP suffix, so register it once, not once per DFSP
            openStep(WORKER_SEND_CALLBACK, callbacks::send, null);
        }
    }

    /** A step that moves no money. */
    private void openStep(String jobType, Step step, UnaryOperator<Map<String, Object>> ifFailed) {
        zeebeClient.newWorker().jobType(jobType).handler(step(step, ifFailed)).name(jobType).maxJobsActive(workerMaxJobs).open();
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
}
