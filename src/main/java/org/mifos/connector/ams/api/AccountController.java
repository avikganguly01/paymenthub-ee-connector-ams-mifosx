package org.mifos.connector.ams.api;

import org.json.JSONObject;
import org.mifos.connector.ams.fineract.FineractClient;
import org.mifos.connector.ams.fineract.FineractErrors;
import org.mifos.connector.ams.fineract.FineractRefusedException;
import org.mifos.connector.ams.tenant.TenantNotExistException;
import org.mifos.connector.common.ams.dto.ClientData;
import org.mifos.connector.common.ams.dto.InteropAccountDTO;
import org.mifos.connector.common.worker.TryAgainException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestClientResponseException;

/** Answers what other services ask about an account. They name it by a phone number or another identifier. */
@RestController
class AccountController {

    private static final Logger logger = LoggerFactory.getLogger(AccountController.class);
    private static final String UNREACHABLE = "The account management system could not be reached";

    private final FineractClient fineract;

    AccountController(@Qualifier("fineractForPaths") FineractClient fineract) {
        this.fineract = fineract;
    }

    @GetMapping("/")
    void root() {}

    /** Not supported: always empty. */
    @GetMapping("/ams/accounts/{idType}/{id}/statemententries")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void statementEntries() {}

    @GetMapping("/ams/accounts/{idType}/{id}/{what:status|accountname|balance|transactions}")
    ResponseEntity<String> read(@PathVariable String idType, @PathVariable String id, @PathVariable String what,
            @RequestHeader(name = "Platform-TenantId", required = false) String tenant) {
        String nobody = "No account for " + idType + " " + id;
        String accountId;
        try {
            accountId = fineract.accountId(tenant, idType, id).orElse(null);
        } catch (TenantNotExistException unknownBank) {
            return error(400, "Unknown tenant " + tenant);
        } catch (RestClientException | TryAgainException failure) {
            return lookupFailed(failure, what, nobody);
        }
        if (accountId == null) {
            return error(404, nobody);
        }
        try {
            return json(200, switch (what) {
                case "status" -> status(fineract.account(tenant, accountId));
                case "accountname" -> name(tenant, fineract.account(tenant, accountId).getClientId());
                case "balance" -> balance(fineract.account(tenant, accountId));
                default -> fineract.transactions(tenant, accountId);
            });
        } catch (RuntimeException failure) {
            return readFailed(failure, what);
        }
    }

    private static ResponseEntity<String> lookupFailed(RuntimeException failure, String what, String nobody) {
        if (failure instanceof RestClientResponseException answer && answer.getStatusCode().isError()) {
            int status = answer.getStatusCode().value();
            // a page of a proxy doesn't mean that nobody has the identifier
            return isJson(answer) ? error(status, status >= 500 ? UNREACHABLE : nobody) : ResponseEntity.status(status).build();
        }
        // a caller reads a 400 as "this account isn't valid"; after a 503 the lookup is tried again (PHEE-505)
        return "status".equals(what) ? error(503, UNREACHABLE) : ResponseEntity.badRequest().build();
    }

    private static ResponseEntity<String> readFailed(RuntimeException failure, String what) {
        if (answer(failure) instanceof RestClientResponseException answer && answer.getStatusCode().isError()) {
            int status = answer.getStatusCode().value();
            return "transactions".equals(what) && isJson(answer) ? json(status, answer.getResponseBodyAsString())
                    : ResponseEntity.status(status).build();
        }
        logger.warn("An account was found but couldn't be read: {}", failure.getClass().getSimpleName());
        return ResponseEntity.internalServerError().build();
    }

    private static String status(InteropAccountDTO account) {
        return new JSONObject().put("accountStatus", account.getStatus().getCode()).put("subStatus", account.getSubStatus().getCode())
                .put("lei", "").toString();
    }

    private static String balance(InteropAccountDTO account) {
        return new JSONObject().put("currentBalance", account.getAccountBalance().toString())
                .put("availableBalance", account.getAvailableBalance().toString()).put("reservedBalance", "").put("unclearedBalance", "")
                .put("currency", account.getCurrency()).put("accountStatus", account.getStatus().getCode()).toString();
    }

    private String name(String tenant, String clientId) {
        String image = image(tenant, clientId);
        ClientData client = fineract.client(tenant, clientId);
        JSONObject name = new JSONObject().put("title", "").put("firstName", client.getFirstname())
                .put("middleName", client.getMiddlename()).put("lastName", client.getLastname()).put("fullName", client.getFullname())
                .put("nativeName", client.getDisplayName());
        return new JSONObject().put("name", name).put("lei", "").put("image", image).toString();
    }

    /** What Fineract answers, also if that is an error: a customer without an image still has a name. */
    private String image(String tenant, String clientId) {
        try {
            return fineract.clientImage(tenant, clientId);
        } catch (FineractRefusedException | RestClientResponseException failure) {
            return ((RestClientResponseException) answer(failure)).getResponseBodyAsString();
        }
    }

    private static Throwable answer(RuntimeException failure) {
        return failure instanceof FineractRefusedException ? failure.getCause() : failure;
    }

    private static boolean isJson(RestClientResponseException answer) {
        return FineractErrors.of(answer).payload() != null;
    }

    private static ResponseEntity<String> error(int status, String description) {
        return json(status, new JSONObject().put("errorCode", status).put("errorDescription", description).toString());
    }

    private static ResponseEntity<String> json(int status, String body) {
        return ResponseEntity.status(status).contentType(MediaType.APPLICATION_JSON).body(body);
    }
}
