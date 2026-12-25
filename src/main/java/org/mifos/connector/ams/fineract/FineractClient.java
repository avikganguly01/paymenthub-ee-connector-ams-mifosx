package org.mifos.connector.ams.fineract;

import static java.nio.charset.StandardCharsets.UTF_8;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.net.URI;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.regex.Pattern;
import org.mifos.connector.ams.fineract.FineractErrors.FineractError;
import org.mifos.connector.ams.properties.AmsLocalProperties;
import org.mifos.connector.ams.properties.MockServiceProperties;
import org.mifos.connector.ams.tenant.TenantService;
import org.mifos.connector.common.ams.dto.ClientData;
import org.mifos.connector.common.ams.dto.InteropAccountDTO;
import org.mifos.connector.common.ams.dto.QuoteFspRequestDTO;
import org.mifos.connector.common.ams.dto.QuoteFspResponseDTO;
import org.mifos.connector.common.ams.dto.TransferActionType;
import org.mifos.connector.common.ams.dto.TransferFspRequestDTO;
import org.mifos.connector.common.worker.CannotRetryException;
import org.mifos.connector.common.worker.TryAgainException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientResponseException;
import org.springframework.web.util.DefaultUriBuilderFactory;
import org.springframework.web.util.DefaultUriBuilderFactory.EncodingMode;

/**
 * Every call this connector makes to Fineract. Refusals and faults are exceptions; see FineractErrors.
 *
 * <p>
 * An answer that isn't clear is always a fault, never "not found" and never a refusal. Texts of exceptions and logs
 * name no customer: an address is logged with its placeholders, a body never.
 */
@Component
public class FineractClient {

    public static final String IDEMPOTENCY_KEY_HEADER = "Idempotency-Key";
    /** "true" on an answer that Fineract gave to this key before. */
    public static final String CACHED_HEADER = "x-served-from-cache";
    /** Keys used for one payment. A person who runs a refused step again uses up one each time. */
    public static final int MAX_KEYS = 20;
    /** The length of Fineract's column. */
    private static final int MAX_KEY_LENGTH = 50;
    private static final long CONFLICT_PAUSE_MS = 200;
    private static final long STORED_ANSWER_PAUSE_MS = 5000;

    private static final int DEPOSIT = 1;
    private static final int WITHDRAWAL = 2;
    private static final int PAGE_SIZE = 500;
    /** Fineract sorts the whole account again for each page, and the search has to end before its job does. */
    private static final int MAX_PAGES = 100;

    private static final Logger logger = LoggerFactory.getLogger(FineractClient.class);

    /** Sends the + of a phone number as it is, and escapes a slash in an alias. */
    private static final DefaultUriBuilderFactory ADDRESSES = new DefaultUriBuilderFactory();

    static {
        ADDRESSES.setEncodingMode(EncodingMode.URI_COMPONENT);
    }

    /** A . or .. between slashes. */
    private static final Pattern DOTS = Pattern.compile("(^|/)\\.\\.?(/|$)");

    private final RestClient http;
    private final TenantService tenants;
    private final AmsLocalProperties ams;
    private final MockServiceProperties stub;
    private final ObjectMapper json;

    public FineractClient(RestClient http, TenantService tenants, AmsLocalProperties ams, MockServiceProperties stub, ObjectMapper json) {
        this.http = http;
        this.tenants = tenants;
        this.ams = ams;
        this.stub = stub;
        this.json = json;
    }

    /** The account that a phone number or another identifier belongs to; empty = nobody has this identifier. */
    public Optional<String> accountId(String tenant, String idType, String idValue) {
        String host = ams.enabled() ? ams.interop().host() : stub.interop().host();
        String path = ams.enabled() ? ams.interop().partiesPath() : stub.interop().partiesPath();
        return find(tenant, host, path, Map.of("idType", idType, "idValue", idValue)).map(party -> {
            String accountId = party.path("accountId").asText("");
            if (accountId.isBlank()) {
                throw unexpectedAnswer();
            }
            return accountId;
        });
    }

    /** Holds, books or releases money, and returns Fineract's answer as sent. */
    public String transfer(String tenant, TransferActionType action, TransferFspRequestDTO request) {
        String host = ams.enabled() ? ams.interop().host() : stub.interop().host();
        String path = ams.enabled() ? ams.interop().transfersPath() : stub.interop().transfersPath();
        // the role, because in a payment within one bank both sides can have the same transfer code
        String id = required(request.getTransferCode()) + "-" + request.getTransactionRole();
        return pay(tenant, host, path + "?action={action}", Map.of("action", action), write(request), id, true, CONFLICT_PAUSE_MS);
    }

    /** {@code body} is JSON. Returns Fineract's answer as sent. */
    @SuppressWarnings("checkstyle:AvoidHidingCauseException") // its text would be the incident's
    public String repayLoan(String tenant, String accountNumber, String body, String transactionId) {
        String host = ams.enabled() ? ams.loan().host() : stub.loan().host();
        String path = ams.enabled() ? ams.loan().repaymentPath() : stub.loan().repaymentPath();
        try {
            return pay(tenant, host, path, Map.of("accountNumber", accountNumber), body, required(transactionId), false, CONFLICT_PAUSE_MS);
        } catch (RestClientResponseException answer) {
            if (FineractErrors.isNoOpenLoan(FineractErrors.of(answer))) {
                throw new TryAgainException("The loan is closed or unknown. An earlier try may have paid it off: "
                        + "look for the repayment in Fineract before you fail this payment.");
            }
            throw answer;
        }
    }

    /** Moves money between two savings accounts. Returns the transfer's ID in Fineract, null if the answer has none. */
    public Long accountTransfer(String tenant, Map<String, Object> body, String transactionId, long conflictPauseMs) {
        String answer = pay(tenant, ams.account().host(), ams.account().baseUrl() + "/accounttransfers", Map.of(), write(body),
                required(transactionId), false, conflictPauseMs);
        JsonNode id = answer.isBlank() ? null : read(answer, JsonNode.class).get("resourceId");
        return id == null ? null : id.asLong();
    }

    /** A savings account by the ID that {@link #accountId} returns; empty = Fineract has no such account. */
    public Optional<JsonNode> savingsAccount(String tenant, String accountId) {
        Optional<JsonNode> account = find(tenant, ams.account().host(), ams.account().savingsaccountsPath() + "/external-id/{accountId}",
                Map.of("accountId", accountId));
        if (account.isPresent() && !account.get().path("id").isIntegralNumber()) {
            throw unexpectedAnswer();
        }
        return account;
    }

    /** Whether money was taken from the account under this code. An entry that was reversed doesn't count. */
    public boolean hasWithdrawal(String tenant, String accountId, String transferCode) {
        return hasEntry(tenant, accountId, transferCode, WITHDRAWAL);
    }

    /** Whether money was paid into the account under this code. An entry that was reversed doesn't count. */
    public boolean hasDeposit(String tenant, String accountId, String transferCode) {
        return hasEntry(tenant, accountId, transferCode, DEPOSIT);
    }

    public QuoteFspResponseDTO quote(String tenant, QuoteFspRequestDTO request) {
        return read(call(tenant, HttpMethod.POST, ams.interop().host(), ams.interop().quotesPath(), Map.of(), write(request)),
                QuoteFspResponseDTO.class);
    }

    public InteropAccountDTO account(String tenant, String accountId) {
        return read(call(tenant, HttpMethod.GET, ams.interop().host(), ams.interop().accountsPath(), Map.of("externalAccountId", accountId),
                null), InteropAccountDTO.class);
    }

    /** Fineract's answer as sent. */
    public String transactions(String tenant, String accountId) {
        return call(tenant, HttpMethod.GET, ams.account().host(), ams.interop().accountsPath() + "/transactions",
                Map.of("externalAccountId", accountId), null);
    }

    public ClientData client(String tenant, Object clientId) {
        return read(call(tenant, HttpMethod.GET, ams.customer().host(), ams.customer().path(), Map.of("clientId", clientId), null),
                ClientData.class);
    }

    public String clientImage(String tenant, Object clientId) {
        return call(tenant, HttpMethod.GET, ams.customer().host(), ams.customer().image(), Map.of("clientId", clientId), null);
    }

    public String savingsAccounts(String tenant) {
        return call(tenant, HttpMethod.GET, ams.account().host(), ams.account().savingsaccountsPath(), Map.of(), null);
    }

    public void addIdentifier(String tenant, String idType, String idValue, String accountId) {
        call(tenant, HttpMethod.POST, ams.interop().host(), ams.interop().partiesPath(), Map.of("idType", idType, "idValue", idValue),
                write(Map.of("accountId", accountId)));
    }

    public void removeIdentifier(String tenant, String idType, String idValue) {
        call(tenant, HttpMethod.DELETE, ams.interop().host(), ams.interop().partiesPath(), Map.of("idType", idType, "idValue", idValue),
                null);
    }

    /** The key for the try after {@code attempt - 1} answers that are stored under the keys before. */
    public static String idempotencyKey(String id, int attempt) {
        String key = attempt == 1 ? id : id + "#" + attempt;
        return key.length() <= MAX_KEY_LENGTH ? key : UUID.nameUUIDFromBytes(key.getBytes(UTF_8)).toString();
    }

    private static String required(String id) {
        if (id == null || id.isBlank()) {
            throw new CannotRetryException("A payment has no ID, so Fineract couldn't tell a repeat of it from another payment");
        }
        return id;
    }

    /**
     * Fineract answers a repeated key with its first answer, so a payment whose answer was lost isn't made twice. A
     * conflict booked nothing, but its key would bring it back every time. So the payment gets the next key, and every
     * later try goes through the same keys and stops at a success.
     *
     * <p>
     * A stored answer isn't always the last one: after a conflict Fineract runs the first request again by itself, by
     * default after 1 and 2 seconds, and shows the conflict until that has ended. So before the first stored answer is
     * left behind, its key is asked once more after a longer wait. That one wait covers all earlier tries.
     *
     * <p>
     * {@code recognised}: Fineract also knows the payment by its transfer code. Only then any other stored failure is
     * left behind in the same way.
     */
    private String pay(String tenant, String host, String path, Map<String, ?> variables, String body, String id, boolean recognised,
            long conflictPauseMs) {
        int attempt = 1;
        int newConflicts = 0;
        boolean waited = false;
        while (true) {
            try {
                String done = send(tenant, HttpMethod.POST, host, path, variables, body, idempotencyKey(id, attempt));
                if (waitsForApproval(done)) {
                    throw new CannotRetryException("This waits for approval in Fineract, nothing has moved yet");
                }
                return done;
            } catch (RestClientResponseException answer) {
                boolean stored = answer.getResponseHeaders() != null
                        && "true".equalsIgnoreCase(answer.getResponseHeaders().getFirst(CACHED_HEADER));
                FineractError error = FineractErrors.of(answer);
                // 425: Fineract is still at work on this key. "Already" stays true, but Fineract checks other things
                // before it, and under the next key one of those could be the answer.
                boolean nextKey = FineractErrors.isConflict(error)
                        || (recognised && stored && answer.getStatusCode().value() != 425 && !FineractErrors.isRepeat(error));
                if (nextKey && stored && !waited) {
                    waited = true;
                    pause(STORED_ANSWER_PAUSE_MS);
                    continue;
                }
                // a try has to end before its job does, so after three repeats Zeebe makes the next one
                if (!nextKey || attempt == MAX_KEYS || (!stored && ++newConflicts > 3)) {
                    throw refusalOrFault(answer);
                }
                if (!stored) {
                    pause(conflictPauseMs);
                }
                attempt++;
            }
        }
    }

    /** Fineract also answers 200 when a second person has to approve the request first. */
    private boolean waitsForApproval(String answer) {
        try {
            return json.readTree(answer).path("rollbackTransaction").asBoolean();
        } catch (JsonProcessingException unreadable) {
            return false;
        }
    }

    /** Overridden in tests, so that they don't wait. */
    protected void pause(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted while waiting after a conflict in Fineract", interrupted);
        }
    }

    private boolean hasEntry(String tenant, String accountId, String transferCode, int type) {
        long id = savingsAccount(tenant, accountId)
                .orElseThrow(() -> new TryAgainException("Fineract doesn't find the account of this payment")).get("id").asLong();
        String path = ams.account().savingsaccountsPath() + "/{id}/transactions/search?types={type}&offset={page}&limit=" + PAGE_SIZE;
        for (int page = 0; page < MAX_PAGES; page++) {
            // offset is the number of the page, not of the row: Fineract calls PageRequest.of(offset, limit)
            Map<String, ?> variables = Map.of("id", id, "type", type, "page", page);
            JsonNode entries = read(send(tenant, HttpMethod.GET, ams.account().host(), path, variables, null, null), JsonNode.class)
                    .path("content");
            if (!entries.isArray()) {
                throw unexpectedAnswer();
            }
            for (JsonNode entry : entries) {
                if (entry.path("transactionType").path("id").asInt() == type && !entry.path("reversed").asBoolean()
                        && transferCode.equals(entry.path("paymentDetailData").path("receiptNumber").asText())) {
                    return true;
                }
            }
            if (entries.size() < PAGE_SIZE) {
                return false;
            }
        }
        throw new CannotRetryException("The account has too many entries to look for this payment. The README says what to do.");
    }

    private Optional<JsonNode> find(String tenant, String host, String path, Map<String, ?> variables) {
        try {
            return Optional.of(read(send(tenant, HttpMethod.GET, host, path, variables, null, null), JsonNode.class));
        } catch (RestClientResponseException answer) {
            if (FineractErrors.isNotFound(FineractErrors.of(answer))) {
                return Optional.empty();
            }
            throw answer;
        }
    }

    private String call(String tenant, HttpMethod method, String host, String path, Map<String, ?> variables, String body) {
        try {
            return send(tenant, method, host, path, variables, body, null);
        } catch (RestClientResponseException answer) {
            throw refusalOrFault(answer);
        }
    }

    private static RuntimeException refusalOrFault(RestClientResponseException answer) {
        FineractError error = FineractErrors.of(answer);
        return FineractErrors.isRefusal(error) ? new FineractRefusedException(error, answer) : answer;
    }

    /** Sends one request once. Any status but 2xx is thrown as a RestClientResponseException. */
    @SuppressWarnings("checkstyle:AvoidHidingCauseException") // its text holds the address
    private String send(String tenant, HttpMethod method, String host, String path, Map<String, ?> variables, String body, String key) {
        String address = StringUtils.trimTrailingCharacter(host, '/') + path;
        if (variables.values().stream().anyMatch(value -> DOTS.matcher(String.valueOf(value)).find())) {
            // escaping isn't enough: these can be taken out on the way, and the rest is another address
            throw FineractErrors.nobodyHasThisIdentifier();
        }
        // what comes after a semicolon would be cut off
        URI uri = URI.create(ADDRESSES.expand(address, variables).toString().replace(";", "%3B"));
        RestClient.RequestBodySpec request = http.method(method).uri(uri)
                .headers(headers -> tenants.getHeaders(tenant).forEach((name, value) -> headers.set(name, String.valueOf(value))));
        if (key != null) {
            request.header(IDEMPOTENCY_KEY_HEADER, key);
        }
        if (body != null) {
            // as bytes, because Spring writes a text to its debug log
            request.contentType(MediaType.APPLICATION_JSON).body(body.getBytes(UTF_8));
        }
        try {
            return request.exchange((sent, answer) -> {
                byte[] content = answer.getBody().readAllBytes();
                if (answer.getStatusCode().is2xxSuccessful()) {
                    return new String(content, UTF_8);
                }
                var error = new RestClientResponseException("Fineract answered " + answer.getStatusCode().value(), answer.getStatusCode(),
                        answer.getStatusText(), answer.getHeaders(), content, UTF_8);
                // the address without its variables
                logger.info("Fineract answered {} {} to {} {}", answer.getStatusCode().value(), FineractErrors.of(error).code(), method,
                        address);
                throw error;
            });
        } catch (ResourceAccessException noAnswer) {
            logger.info("No answer from Fineract to {} {}", method, address);
            throw new ResourceAccessException("No answer from Fineract", (IOException) noAnswer.getCause());
        }
    }

    @SuppressWarnings("checkstyle:AvoidHidingCauseException") // its text quotes the answer
    private <T> T read(String answer, Class<T> type) {
        try {
            return json.readValue(answer, type);
        } catch (JsonProcessingException unreadable) {
            throw unexpectedAnswer();
        }
    }

    private String write(Object body) {
        try {
            return json.writeValueAsString(body);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("The request to Fineract can't be written as JSON", e);
        }
    }

    private static TryAgainException unexpectedAnswer() {
        return new TryAgainException("Fineract's answer is not the expected JSON");
    }
}
