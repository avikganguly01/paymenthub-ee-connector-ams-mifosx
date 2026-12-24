package org.mifos.connector.ams.fineract;

import static java.nio.charset.StandardCharsets.UTF_8;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.util.List;
import java.util.Set;
import org.mifos.connector.ams.interop.errordto.ErrorResponse;
import org.springframework.web.client.RestClientResponseException;

/** What Fineract's error answers mean. The only place that knows its error codes. */
public final class FineractErrors {

    /** Another posting to the account got in first. Fineract booked nothing. */
    public static final String CONFLICT_CODE = "error.msg.platform.service.query.conflict";

    private static final String NOBODY_HAS_THIS_IDENTIFIER = "error.msg.interop.account.not.found";
    private static final String NO_SUCH_SAVINGS_ACCOUNT = "error.msg.saving.account.id.invalid";
    private static final String NO_OPEN_LOAN = "error.msg.loan.account.id.invalid";
    private static final String TOO_LITTLE_MONEY = "insufficient.account.balance";
    private static final String NO_SUCH_HOLD = "error.msg.interop.onhold.transfer.missing";
    /** Fineract swaps the two: a repeated hold gets "committed", a repeated booking "on hold". */
    private static final Set<String> REPEATS = Set.of("error.msg.interop.transfer.already.committed",
            "error.msg.interop.transfer.already.on.hold");

    // A refusal is final, so a code belongs here only if Fineract says no to this payment, not to our login or to
    // itself.
    private static final Set<Integer> REFUSAL_STATUSES = Set.of(400, 403, 404);
    private static final Set<String> REFUSALS = Set.of(NOBODY_HAS_THIS_IDENTIFIER, NO_SUCH_SAVINGS_ACCOUNT, NO_SUCH_HOLD,
            "error.msg.interop.transaction.not.allowed", "error.msg.savings.account.debit.transaction.not.allowed",
            "error.msg.savings.account.credit.transaction.not.allowed", "error.msg.accounttransfer.different.currencies",
            "error.msg.loan.must.be.active.fully.paid.or.overpaid", "error.msg.loan.application.repayment.date.on.holiday",
            "error.msg.loan.application.repayment.date.on.non.working.day", "error.msg.loan.transaction.cannot.be.a.future.date",
            "error.msg.loan.transaction.cannot.be.before.disbursement.date",
            "error.msg.loan.repayment.or.waiver.cannot.be.made.before.last.transaction.date",
            "error.msg.loan.repayment.or.waiver.cannot.be.made.before.client.transfer.date",
            "error.msg.loan.transaction.cant.be.created.because.later.charge.refund.exists");
    private static final List<String> REFUSALS_START_WITH = List.of("validation.msg.", "error.msg.currency.currencyCode");
    private static final List<String> REFUSALS_CONTAIN = List.of(TOO_LITTLE_MONEY, "not.active", "inactive", "blocked", "closed");

    private static final ObjectMapper JSON = new ObjectMapper().configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);

    private FineractErrors() {}

    /**
     * {@code code} and {@code payload} are null if the answer isn't Fineract's. {@code message} can name a customer.
     */
    public record FineractError(int status, String code, String message, ErrorResponse payload) {
    }

    public static FineractError of(RestClientResponseException answer) {
        int status = answer.getStatusCode().value();
        try {
            JsonNode body = JSON.readTree(answer.getResponseBodyAsByteArray());
            return new FineractError(status, text(body, "userMessageGlobalisationCode", null),
                    text(body, "defaultUserMessage", answer.getStatusText()), JSON.treeToValue(body, ErrorResponse.class));
        } catch (IOException notFineracts) {
            return new FineractError(status, null, answer.getStatusText(), null);
        }
    }

    static RestClientResponseException nobodyHasThisIdentifier() {
        String body = "{\"userMessageGlobalisationCode\":\"" + NOBODY_HAS_THIS_IDENTIFIER + "\"}";
        return new RestClientResponseException("Not asked in Fineract", 404, "Not Found", null, body.getBytes(UTF_8), UTF_8);
    }

    private static String text(JsonNode body, String field, String otherwise) {
        return body.path("errors").path(0).path(field).asText(body.path(field).asText(otherwise));
    }

    static boolean isRefusal(FineractError error) {
        String code = error.code();
        return code != null && REFUSAL_STATUSES.contains(error.status()) && !code.contains("not.authorized")
                && (REFUSALS.contains(code) || REPEATS.contains(code) || REFUSALS_START_WITH.stream().anyMatch(code::startsWith)
                        || REFUSALS_CONTAIN.stream().anyMatch(code::contains));
    }

    static boolean isConflict(FineractError error) {
        return error.status() == 409 && CONFLICT_CODE.equals(error.code());
    }

    /** Fineract itself says so. A 404 without its code can come from a proxy. */
    static boolean isNotFound(FineractError error) {
        return error.status() == 404 && (NOBODY_HAS_THIS_IDENTIFIER.equals(error.code()) || NO_SUCH_SAVINGS_ACCOUNT.equals(error.code()));
    }

    /** Fineract looks for the loan before the key, so an earlier try of ours may have paid it off. */
    static boolean isNoOpenLoan(FineractError error) {
        return NO_OPEN_LOAN.equals(error.code());
    }

    /** Fineract has this hold or booking already. A hold counts also after its release. */
    public static boolean isRepeat(FineractError error) {
        return error.code() != null && REPEATS.contains(error.code());
    }

    /** Nothing is held under the transfer code: it never was, or it was released or booked. */
    public static boolean isNoSuchHold(FineractError error) {
        return NO_SUCH_HOLD.equals(error.code());
    }

    public static boolean isInsufficientBalance(FineractError error) {
        return error.code() != null && error.code().contains(TOO_LITTLE_MONEY);
    }
}
