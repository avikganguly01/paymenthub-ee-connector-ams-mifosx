package org.mifos.connector.ams.fineract;

import org.mifos.connector.ams.fineract.FineractErrors.FineractError;
import org.mifos.connector.ams.zeebe.ZeebeVariables;
import org.mifos.connector.common.worker.TransactionFailedException;
import org.springframework.web.client.RestClientResponseException;

/** Fineract said no to this payment, and trying again won't change that. */
public class FineractRefusedException extends TransactionFailedException {

    private final FineractError error;

    FineractRefusedException(FineractError error, RestClientResponseException answer) {
        super(error.code(), error.message());
        this.error = error;
        with(ZeebeVariables.ERROR_PAYLOAD, error.payload());
        initCause(answer);
    }

    public FineractError error() {
        return error;
    }
}
