package org.mifos.connector.ams.recording;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mifos.connector.common.worker.WorkerHarness.Outcome;

class OnUsTransferTest extends FineractRecording {

    private static final String ON_US = "onus-transfer-greenbank";
    static final Map<String, Object> JOB = Map.of("tenantId", "greenbank", "transactionId", "tx-1", "channelRequest", """
            {"payer":{"partyIdInfo":{"partyIdType":"MSISDN","partyIdentifier":"%s"}},
             "payee":{"partyIdInfo":{"partyIdType":"ALIAS","partyIdentifier":"my alias"}},
             "amount":{"amount":"100.10","currency":"USD"}}""".formatted(PHONE));

    @BeforeEach
    void bothAreCustomers() {
        customer("MSISDN", "payer-account", 11, 7, 1);
        customer("ALIAS", "payee-account", 12, 8, 2);
    }

    private static void customer(String idType, String externalId, int savings, int client, int office) {
        answer("GET", "/interoperation/parties/" + idType + "/.*", 200, "{\"accountId\":\"" + externalId + "\"}");
        answer("GET", "/savingsaccounts/external-id/" + externalId, 200, """
                {"id":%d,"clientId":%d,"status":{"active":true},"currency":{"code":"USD","decimalPlaces":2}}""".formatted(savings, client));
        answer("GET", "/clients/" + client, 200, "{\"officeId\":" + office + "}");
    }

    @Test
    void aCustomerIsPaidWithOneTransfer() {
        answer("POST", "/accounttransfers", 200, "{\"resourceId\":55}");

        completes(ON_US, JOB,
                Map.of("onUsTransferFailed", false, "offUsAllowed", false, "destinationFspId", "greenbank", "onUsTransferId", 55));

        List<String> expected = new ArrayList<>(lookups("MSISDN/" + PHONE, "payer-account", 7));
        expected.addAll(lookups("ALIAS/my%20alias", "payee-account", 8));
        expected.add("greenbank POST account:/accounttransfers application/json " + json("""
                {"fromOfficeId":1,"fromClientId":7,"fromAccountType":2,"fromAccountId":11,
                "toOfficeId":2,"toClientId":8,"toAccountType":2,"toAccountId":12,"dateFormat":"dd MMMM yyyy","locale":"en",
                "transferDate":"%s","transferAmount":"100.10","transferDescription":"Payment Hub on-us payment tx-1"}"""
                .formatted(LocalDate.now(ZoneOffset.UTC).format(DateTimeFormatter.ofPattern("dd MMMM yyyy", Locale.ENGLISH)))));
        assertThat(received()).isEqualTo(expected);
        assertThat(keys()).containsExactly("tx-1");
    }

    private static List<String> lookups(String party, String externalId, int client) {
        return List.of("greenbank GET account:/interoperation/parties/" + party,
                "greenbank GET account:/savingsaccounts/external-id/" + externalId, "greenbank GET account:/clients/" + client);
    }

    private static List<String> keys() {
        return requests().stream().filter(request -> request.getUrl().endsWith("/accounttransfers"))
                .map(request -> request.getHeader("Idempotency-Key")).toList();
    }

    @Test
    void aPayeeWhoIsNotACustomerIsPaidThroughTheSwitch() {
        answer("GET", "/interoperation/parties/ALIAS/.*", 404, refusal("error.msg.interop.account.not.found"));

        completes(ON_US, JOB, Map.of("onUsTransferFailed", true, "offUsAllowed", true));
        assertThat(keys()).isEmpty();
    }

    @ParameterizedTest
    @CsvSource({ "error.msg.savingsaccount.transaction.insufficient.account.balance, PayerInsufficientBalance",
            "error.msg.savingsaccount.not.active, ExtValidationError" })
    void aRefusedTransferIsNotPaidThroughTheSwitch(String fineractsCode, String errorCode) {
        answer("POST", "/accounttransfers", 403, refusal(fineractsCode));

        completes(ON_US, JOB,
                Map.of("onUsTransferFailed", true, "offUsAllowed", false, "errorCode", errorCode, "errorInformation", "Not possible."));
        assertThat(keys()).containsExactly("tx-1");
    }

    @Test
    void aConflictIsTriedAgainUnderTheNextKey() {
        answer("POST", "/accounttransfers", 200, "{\"resourceId\":55}");
        answerConflictFirst(2, "/accounttransfers");

        assertThat(completed(ON_US, JOB)).containsEntry("onUsTransferFailed", false).containsEntry("onUsTransferId", 55);
        assertThat(keys()).containsExactly("tx-1", "tx-1#2", "tx-1#3");
    }

    @Test
    void aSixthConflictEndsTheTry() {
        answerConflictFirst(6, "/accounttransfers");

        assertThat(zeebe.run(ON_US, JOB).retriesLeft()).isEqualTo(2);
        assertThat(keys()).containsExactly("tx-1", "tx-1#2", "tx-1#3", "tx-1#4", "tx-1#5", "tx-1#6");
    }

    /** Some HTTP clients repeat a request by themselves after these answers. */
    @Test
    void aTransferIsSentOnceInATry() {
        loseAnswer("POST", "/accounttransfers");
        zeebe.run(ON_US, JOB);
        for (int status : List.of(503, 429)) {
            answer("POST", "/accounttransfers", status, SERVER_ERROR);
            zeebe.run(ON_US, JOB);
        }
        assertThat(keys()).containsExactly("tx-1", "tx-1", "tx-1");
    }

    @Test
    void today_aServerErrorIsTriedAgainAtOnce() {
        answer("POST", "/accounttransfers", 500, "{}");
        assertThat(zeebe.run(ON_US, JOB)).isEqualTo(triedAgain("Fineract unreachable for on-us transfer tx-1: InternalServerError"));

        answer("GET", "/interoperation/parties/MSISDN/.*", 502, GATEWAY_ERROR);
        assertThat(zeebe.run(ON_US, JOB)).isEqualTo(triedAgain("Looking up the payer for on-us transfer tx-1 failed: BadGateway"));
    }

    @Test
    void today_noAnswerIsTriedAgainAtOnce() {
        loseAnswer("POST", "/accounttransfers");
        assertThat(zeebe.run(ON_US, JOB)).isEqualTo(triedAgain("Fineract unreachable for on-us transfer tx-1: ResourceAccessException"));

        assertThat(runWhileFineractIsDown(ON_US, JOB))
                .isEqualTo(triedAgain("Looking up the payer for on-us transfer tx-1 failed: ResourceAccessException"));
    }

    private static Outcome triedAgain(String message) {
        return new Outcome(null, 2, Duration.ZERO, message);
    }
}
