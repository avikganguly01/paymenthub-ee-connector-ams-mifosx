package org.mifos.connector.ams.recording;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.any;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathMatching;
import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.mifos.connector.ams.recording.MoneyStepsTest.Step;
import org.mifos.connector.ams.recording.OtherStepsTest.Quote;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.TestPropertySource;

/**
 * Without Fineract (AMS_LOCAL_ENABLED=false): most answers are made up, and two steps call the stub in the connector
 * itself.
 */
@TestPropertySource(properties = { "ams.local.enabled=false", "interop-party-registration.enabled=true" })
class StubModeTest extends FineractRecording {

    /** The stub answers without a body. */
    private static final Map<String, Object> DONE_BY_THE_STUB = Map.of("transferCreateFailed", false, "transferResponse-CREATE", "",
            "fineractResponseBody", "");

    @LocalServerPort
    private int stub;

    @DynamicPropertySource
    static void stubsHost(DynamicPropertyRegistry registry) {
        registry.add("mock-service.local.interop.host", () -> FINERACT.baseUrl() + "/interop");
        registry.add("mock-service.local.loan.host", () -> FINERACT.baseUrl() + "/loan");
    }

    @BeforeEach
    void passRequestsOnToTheStub() {
        for (String api : List.of("/interop", "/loan")) {
            FINERACT.stubFor(any(urlPathMatching(api + "/fineract/.*"))
                    .willReturn(aResponse().proxiedFrom("http://localhost:" + stub).withProxyUrlPrefixToRemove(api)));
        }
    }

    /** The account is the stub's, whoever is paid. */
    @Test
    void aDepositIsSentToTheStub() {
        Map<String, Object> job = Step.DEPOSIT.job("ALIAS", "my alias");

        Map<String, Object> completed = completed(Step.DEPOSIT.jobType, job);

        assertVariables(job, completed, DONE_BY_THE_STUB);
        assertThat(received()).containsExactly("greenbank GET /interop/fineract/savingsaccount",
                Step.DEPOSIT.request(Step.DEPOSIT.code).replace("acc-1", "cde3e5ee-214b-423f-97b0-0a0206aecaaf")
                        .replace("interop:/interoperation/transfers", "/interop/fineract/savingsaccount/transfers"));
    }

    @Test
    void aLoanRepaymentIsSentToTheStub() {
        completes(Step.LOAN.jobType, Step.LOAN.job("MSISDN", PHONE), DONE_BY_THE_STUB);
        assertThat(received()).containsExactly(Step.LOAN.request(null).replace("loan:/interoperation/transactions/000000012/loanrepayment",
                "/loan/fineract/transactions/loanrepayment"));
    }

    @ParameterizedTest
    @EnumSource(mode = EnumSource.Mode.EXCLUDE, names = { "DEPOSIT", "LOAN" })
    void theOtherMoneyStepsAreDoneWithoutARequest(Step step) {
        completes(step.jobType, step.job("MSISDN", PHONE), Map.of(step.failureFlag, false));
        assertThat(received()).isEmpty();
    }

    @Test
    void aQuoteIsFree() {
        completes(Quote.PAYER.jobType, Quote.PAYER.job("MSISDN", PHONE), Map.of("localQuoteFailed", false));

        Map<String, Object> free = Map.of("amount", 0, "currency", "USD");
        completes(Quote.PAYEE.jobType, Quote.PAYEE.job("MSISDN", PHONE), Map.of("quoteFailed", false, "fspFee", free, "fspCommission", free,
                "localQuoteResponse", text(Map.of("fspFee", free, "fspCommission", free))));
        assertThat(received()).isEmpty();
    }

    @ParameterizedTest
    @CsvSource({ "MSISDN, +27710101999", "ALIAS, my alias" })
    void aPartyIsFoundWithoutAName(String idType, String id) {
        completes("party-lookup-local-greenbank",
                Map.of("partyIdType", idType, "partyId", id, "tenantId", "bluebank", "payeeTenantId", "greenbank"),
                Map.of("payeePartyResponse", "{\"partyIdInfo\":{\"partyIdType\":\"%s\",\"partyIdentifier\":\"%s\",\"fspId\":\"payerfsp\"}}"
                        .formatted(idType, id)));
        assertThat(received()).isEmpty();
    }

    @Test
    void aRegistrationOnlyGivesACurrency() {
        completes("interop-party-registration-greenbank",
                Map.of("partyIdType", "MSISDN", "partyId", PHONE, "account", "000000012", "tenantId", "greenbank"),
                Map.of("accountCurrency", "TZS"));
        assertThat(received()).isEmpty();
    }

    @Test
    void theAccountIdentifierAndTheCallbackAreTheSameAsWithFineract() {
        completes("account-identifier-greenbank", OtherStepsTest.identify("S000000012"), OtherStepsTest.identified("S", "000000012"));

        answerCallback(200);
        completes("send-callback", OtherStepsTest.callback("", "{}"), Map.of("callbackSuccessful", "true"));
        assertThat(received()).containsExactly("POST /callback text/plain;charset=ISO-8859-1 { }");
    }

    @Test
    void today_anOnUsTransferStillAsksFineract() {
        answer("GET", PARTIES, 404, refusal("error.msg.interop.account.not.found"));

        assertThat(completed("onus-transfer-greenbank", OnUsTransferTest.JOB)).containsEntry("errorCode", "PayerNotFound");
        assertThat(received()).containsExactly("greenbank GET account:/interoperation/parties/MSISDN/" + PHONE);
    }
}
