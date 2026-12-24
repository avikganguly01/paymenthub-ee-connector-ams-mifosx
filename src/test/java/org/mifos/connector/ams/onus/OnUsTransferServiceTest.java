package org.mifos.connector.ams.onus;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.header;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.jsonPath;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withServerError;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withStatus;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mifos.connector.AmsConnectorApplication;
import org.mifos.connector.ams.fineract.FineractClient;
import org.mifos.connector.ams.fineract.FineractErrors;
import org.mifos.connector.ams.onus.OnUsTransferService.Party;
import org.mifos.connector.ams.onus.OnUsTransferService.Result;
import org.mifos.connector.ams.properties.AmsLocalProperties;
import org.mifos.connector.ams.properties.Tenant;
import org.mifos.connector.ams.properties.TenantProperties;
import org.mifos.connector.ams.tenant.TenantService;
import org.mifos.connector.common.exception.PaymentHubError;
import org.mifos.connector.common.worker.CannotRetryException;
import org.mifos.connector.common.worker.TryAgainException;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.ExpectedCount;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.test.web.client.ResponseCreator;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientResponseException;

/** The on-us transfer against a mocked Fineract (PHEE-486). */
class OnUsTransferServiceTest {

    private static final String F = "http://fineract/fineract-provider/api/v1";
    private static final Party PAYER = new Party("MSISDN", "0423810475");
    private static final Party PAYEE = new Party("MSISDN", "0423810477");

    private MockRestServiceServer fineract;
    private OnUsTransferService service;

    @BeforeEach
    void setUp() {
        RestClient.Builder http = RestClient.builder();
        fineract = MockRestServiceServer.bindTo(http).build();
        TenantService tenants = mock(TenantService.class);
        when(tenants.getHeaders(anyString()))
                .thenAnswer(a -> Map.of("Fineract-Platform-TenantId", a.getArgument(0), "Authorization", "Basic x"));
        AmsLocalProperties properties = new AmsLocalProperties("1.2", true, "k", "p", false, null, null,
                new AmsLocalProperties.Account("/savingsaccounts", "http://fineract", "/fineract-provider/api/v1"), null);
        Tenant redbank = new Tenant();
        redbank.setName("redbank");
        redbank.setClosedLoop(true);
        Tenant greenbank = new Tenant();
        greenbank.setName("greenbank");
        TenantProperties tenantProperties = new TenantProperties();
        tenantProperties.setTenants(List.of(redbank, greenbank));
        FineractClient client = new FineractClient(http.build(), tenants, OnUsTransferConfig.addresses(properties), null,
                new AmsConnectorApplication().objectMapper()) {

            @Override
            protected void pause(long millis) {}
        };
        service = new OnUsTransferService(client, properties, tenantProperties,
                Clock.fixed(Instant.parse("2026-11-30T10:00:00Z"), ZoneOffset.UTC), 0);
    }

    /** Expects the three lookups for one party: interop party, savings account by external ID, client. */
    private void party(String msisdn, String externalId, long savingsId, long clientId, long officeId, boolean active) {
        fineract.expect(requestTo(F + "/interoperation/parties/MSISDN/" + msisdn)).andExpect(method(HttpMethod.GET))
                .andExpect(header("Fineract-Platform-TenantId", "redbank"))
                .andRespond(withSuccess("{\"accountId\":\"" + externalId + "\"}", MediaType.APPLICATION_JSON));
        fineract.expect(requestTo(F + "/savingsaccounts/external-id/" + externalId))
                .andRespond(withSuccess("{\"id\":" + savingsId + ",\"clientId\":" + clientId + ",\"status\":{\"active\":" + active
                        + "},\"currency\":{\"code\":\"USD\"}}", MediaType.APPLICATION_JSON));
        fineract.expect(requestTo(F + "/clients/" + clientId))
                .andRespond(withSuccess("{\"id\":" + clientId + ",\"officeId\":" + officeId + "}", MediaType.APPLICATION_JSON));
    }

    @Test
    void paysThePayeeInOneTransfer_acrossBranches_withTheTransactionIdAsIdempotencyKey() {
        party("0423810475", "ext-1", 1, 1, 1, true);
        party("0423810477", "ext-3", 3, 3, 2, true);
        fineract.expect(requestTo(F + "/accounttransfers")).andExpect(method(HttpMethod.POST))
                .andExpect(header(FineractClient.IDEMPOTENCY_KEY_HEADER, "tx-1")).andExpect(jsonPath("$.fromAccountId").value(1))
                .andExpect(jsonPath("$.fromOfficeId").value(1)).andExpect(jsonPath("$.toAccountId").value(3))
                .andExpect(jsonPath("$.toOfficeId").value(2)).andExpect(jsonPath("$.toClientId").value(3))
                .andExpect(jsonPath("$.transferAmount").value("12.50"))
                .andRespond(withSuccess("{\"savingsId\":1,\"resourceId\":42}", MediaType.APPLICATION_JSON));

        Result result = service.transfer("redbank", PAYER, PAYEE, new BigDecimal("12.50"), "USD", "tx-1");

        assertFalse(result.failed());
        assertEquals(42L, result.transferId());
        fineract.verify();
    }

    @Test
    void aPayeeWhoIsNotACustomerIsRefused_andNothingIsPosted() {
        party("0423810475", "ext-1", 1, 1, 1, true);
        fineract.expect(requestTo(F + "/interoperation/parties/MSISDN/0495822412"))
                .andRespond(notFound("error.msg.interop.account.not.found"));

        Result result = service.transfer("redbank", PAYER, new Party("MSISDN", "0495822412"), BigDecimal.ONE, "USD", "tx-2");

        assertTrue(result.failed());
        assertEquals(PaymentHubError.PayeeNotFound.getErrorCode(), result.errorCode());
        assertEquals("redbank pays only its own customers, and the payee is not one", result.errorInformation());
        assertEquals(false, result.offUsAllowed()); // redbank is closed-loop: no switch
        fineract.verify(); // no POST was expected, so none was made
    }

    @Test
    void aPayeeAtAnotherBankIsOffUs_forABankThatUsesTheSwitch() {
        fineract.expect(requestTo(F + "/interoperation/parties/MSISDN/0413356886"))
                .andRespond(withSuccess("{\"accountId\":\"ext-g1\"}", MediaType.APPLICATION_JSON));
        fineract.expect(requestTo(F + "/savingsaccounts/external-id/ext-g1")).andRespond(withSuccess(
                "{\"id\":1,\"clientId\":1,\"status\":{\"active\":true},\"currency\":{\"code\":\"USD\"}}", MediaType.APPLICATION_JSON));
        fineract.expect(requestTo(F + "/clients/1")).andRespond(withSuccess("{\"officeId\":1}", MediaType.APPLICATION_JSON));
        fineract.expect(requestTo(F + "/interoperation/parties/MSISDN/0495822412"))
                .andRespond(notFound("error.msg.interop.account.not.found"));

        Result result = service.transfer("greenbank", new Party("MSISDN", "0413356886"), new Party("MSISDN", "0495822412"), BigDecimal.ONE,
                "USD", "tx-8");

        assertTrue(result.failed());
        assertEquals("The payee is not a customer of greenbank", result.errorInformation());
        assertEquals(true, result.offUsAllowed());
        fineract.verify();
    }

    @Test
    void anInactiveAccountIsRefusedBeforeFineractIsAskedToPost() {
        party("0423810475", "ext-1", 1, 1, 1, true);
        party("0423810477", "ext-3", 3, 3, 2, false);

        Result result = service.transfer("redbank", PAYER, PAYEE, BigDecimal.ONE, "USD", "tx-3");

        assertTrue(result.failed());
        assertEquals(PaymentHubError.InactiveAccountStatus.getErrorCode(), result.errorCode());
        fineract.verify();
    }

    @Test
    void aCurrencyTheAccountsDontHoldIsRefused() {
        party("0423810475", "ext-1", 1, 1, 1, true);
        party("0423810477", "ext-3", 3, 3, 2, true);

        Result result = service.transfer("redbank", PAYER, PAYEE, BigDecimal.ONE, "KES", "tx-4");

        assertTrue(result.failed());
        assertEquals(PaymentHubError.PayeeCurrencyInvalid.getErrorCode(), result.errorCode());
    }

    @Test
    void payingYourselfIsRefused() {
        party("0423810475", "ext-1", 1, 1, 1, true);
        party("0423810475", "ext-1", 1, 1, 1, true);

        Result result = service.transfer("redbank", PAYER, PAYER, BigDecimal.ONE, "USD", "tx-5");

        assertEquals(PaymentHubError.SamePartiesError.getErrorCode(), result.errorCode());
    }

    @Test
    void fineractsInsufficientBalanceIsThePayersInsufficientBalance() {
        party("0423810475", "ext-1", 1, 1, 1, true);
        party("0423810477", "ext-3", 3, 3, 2, true);
        fineract.expect(requestTo(F + "/accounttransfers")).andRespond(withStatus(HttpStatus.FORBIDDEN)
                .contentType(MediaType.APPLICATION_JSON)
                .body("{\"errors\":[{\"userMessageGlobalisationCode\":\"error.msg.savingsaccount.transaction.insufficient.account.balance\","
                        + "\"defaultUserMessage\":\"Insufficient account balance.\"}]}"));

        Result result = service.transfer("redbank", PAYER, PAYEE, new BigDecimal("99999"), "USD", "tx-6");

        assertTrue(result.failed());
        assertEquals(PaymentHubError.PayerInsufficientBalance.getErrorCode(), result.errorCode());
        assertEquals("Insufficient account balance.", result.errorInformation());
    }

    @Test
    void aFineractServerErrorIsThrown_soTheJobIsRetried_withoutTheCustomersNumberInTheMessage() {
        party("0423810475", "ext-1", 1, 1, 1, true);
        party("0423810477", "ext-3", 3, 3, 2, true);
        fineract.expect(ExpectedCount.once(), requestTo(F + "/accounttransfers")).andRespond(withServerError());

        RestClientResponseException e = assertThrows(RestClientResponseException.class,
                () -> service.transfer("redbank", PAYER, PAYEE, BigDecimal.ONE, "USD", "tx-7"));
        assertFalse(e.getMessage().contains("0423810475"));
    }

    private static ResponseCreator notFound(String code) {
        return withStatus(HttpStatus.NOT_FOUND).contentType(MediaType.APPLICATION_JSON).body(fineractError(code));
    }

    private static String fineractError(String code) {
        return "{\"errors\":[{\"userMessageGlobalisationCode\":\"" + code + "\",\"defaultUserMessage\":\"" + code + "\"}]}";
    }

    @Test
    void aConflictPostedNothing_soTheNextKeyIsTried_andACachedConflictIsWalkedPast() {
        party("0423810475", "ext-1", 1, 1, 1, true);
        party("0423810477", "ext-3", 3, 3, 2, true);
        HttpHeaders cached = new HttpHeaders();
        cached.add("x-served-from-cache", "true");
        fineract.expect(ExpectedCount.twice(), requestTo(F + "/accounttransfers"))
                .andExpect(header(FineractClient.IDEMPOTENCY_KEY_HEADER, "tx-9")).andRespond(withStatus(HttpStatus.CONFLICT).headers(cached)
                        .contentType(MediaType.APPLICATION_JSON).body(fineractError(FineractErrors.CONFLICT_CODE)));
        fineract.expect(requestTo(F + "/accounttransfers")).andExpect(header(FineractClient.IDEMPOTENCY_KEY_HEADER, "tx-9#2")).andRespond(
                withStatus(HttpStatus.CONFLICT).contentType(MediaType.APPLICATION_JSON).body(fineractError(FineractErrors.CONFLICT_CODE)));
        fineract.expect(requestTo(F + "/accounttransfers")).andExpect(header(FineractClient.IDEMPOTENCY_KEY_HEADER, "tx-9#3"))
                .andRespond(withSuccess("{\"resourceId\":7}", MediaType.APPLICATION_JSON));

        Result result = service.transfer("redbank", PAYER, PAYEE, BigDecimal.ONE, "USD", "tx-9");

        assertEquals(7L, result.transferId());
        fineract.verify();
    }

    @Test
    void aSuccessUnderALaterKeyStopsTheWalk_soARetryNeverPostsTwice() {
        party("0423810475", "ext-1", 1, 1, 1, true);
        party("0423810477", "ext-3", 3, 3, 2, true);
        fineract.expect(requestTo(F + "/accounttransfers")).andExpect(header(FineractClient.IDEMPOTENCY_KEY_HEADER, "tx-10")).andRespond(
                withStatus(HttpStatus.CONFLICT).contentType(MediaType.APPLICATION_JSON).body(fineractError(FineractErrors.CONFLICT_CODE)));
        fineract.expect(requestTo(F + "/accounttransfers")).andExpect(header(FineractClient.IDEMPOTENCY_KEY_HEADER, "tx-10#2"))
                .andRespond(withSuccess("{\"resourceId\":8}", MediaType.APPLICATION_JSON));

        assertEquals(8L, service.transfer("redbank", PAYER, PAYEE, BigDecimal.ONE, "USD", "tx-10").transferId());
        fineract.verify();
    }

    @Test
    void credentialsAndPermissionsAreFaults_notRefusals() {
        for (HttpStatus status : new HttpStatus[] { HttpStatus.UNAUTHORIZED, HttpStatus.FORBIDDEN }) {
            setUp();
            party("0423810475", "ext-1", 1, 1, 1, true);
            party("0423810477", "ext-3", 3, 3, 2, true);
            fineract.expect(requestTo(F + "/accounttransfers"))
                    .andRespond(withStatus(status).contentType(MediaType.APPLICATION_JSON).body(fineractError("error.msg.not.authorized")));
            assertThrows(RestClientResponseException.class, () -> service.transfer("redbank", PAYER, PAYEE, BigDecimal.ONE, "USD", "tx-11"),
                    status.toString());
        }
    }

    @Test
    void anIdentifierPointingAtAMissingAccountIsNotACustomer() {
        party("0423810475", "ext-1", 1, 1, 1, true);
        fineract.expect(requestTo(F + "/interoperation/parties/MSISDN/0423810477"))
                .andRespond(withSuccess("{\"accountId\":\"ext-gone\"}", MediaType.APPLICATION_JSON));
        fineract.expect(requestTo(F + "/savingsaccounts/external-id/ext-gone")).andRespond(notFound("error.msg.saving.account.id.invalid"));

        Result result = service.transfer("redbank", PAYER, PAYEE, BigDecimal.ONE, "USD", "tx-12");

        assertEquals(PaymentHubError.PayeeNotFound.getErrorCode(), result.errorCode());
    }

    @Test
    void aGroupsAccountIsNotACustomer() {
        party("0423810475", "ext-1", 1, 1, 1, true);
        fineract.expect(requestTo(F + "/interoperation/parties/MSISDN/0423810477"))
                .andRespond(withSuccess("{\"accountId\":\"ext-group\"}", MediaType.APPLICATION_JSON));
        fineract.expect(requestTo(F + "/savingsaccounts/external-id/ext-group"))
                .andRespond(withSuccess("{\"id\":4,\"groupId\":9}", MediaType.APPLICATION_JSON));

        assertEquals(PaymentHubError.PayeeNotFound.getErrorCode(),
                service.transfer("redbank", PAYER, PAYEE, BigDecimal.ONE, "USD", "tx-15").errorCode());
    }

    @Test
    void aPayeeWhoseClientIsUnclearIsTriedAgain() {
        Map<ResponseCreator, Class<? extends Exception>> answers = Map.of(notFound("error.msg.client.id.invalid"),
                RestClientResponseException.class, withSuccess("{}", MediaType.APPLICATION_JSON), TryAgainException.class);
        answers.forEach((client, fault) -> {
            setUp();
            party("0423810475", "ext-1", 1, 1, 1, true);
            fineract.expect(requestTo(F + "/interoperation/parties/MSISDN/0423810477"))
                    .andRespond(withSuccess("{\"accountId\":\"ext-3\"}", MediaType.APPLICATION_JSON));
            fineract.expect(requestTo(F + "/savingsaccounts/external-id/ext-3"))
                    .andRespond(withSuccess("{\"id\":3,\"clientId\":3}", MediaType.APPLICATION_JSON));
            fineract.expect(requestTo(F + "/clients/3")).andRespond(client);

            assertThrows(fault, () -> service.transfer("redbank", PAYER, PAYEE, BigDecimal.ONE, "USD", "tx-17"));
        });
    }

    @Test
    void anUnknownBankIsAWrongSetting() {
        CannotRetryException e = assertThrows(CannotRetryException.class,
                () -> service.transfer("nobank", PAYER, PAYEE, BigDecimal.ONE, "USD", "tx-16"));
        assertEquals("This connector has no settings for bank nobank", e.getMessage());
    }

    @Test
    void anIdentifierIsAPathVariable_soItCantReachAnotherResource() {
        fineract.expect(requestTo(F + "/interoperation/parties/MSISDN/..%2Fclients"))
                .andRespond(notFound("error.msg.interop.account.not.found"));

        Result result = service.transfer("redbank", new Party("MSISDN", "../clients"), PAYEE, BigDecimal.ONE, "USD", "tx-13");

        assertEquals(PaymentHubError.PayerNotFound.getErrorCode(), result.errorCode());
        fineract.verify();
    }

    @Test
    void anAmountThatIsntPositiveOrHasTooManyDecimalsIsRefused_beforePosting() {
        for (BigDecimal amount : new BigDecimal[] { new BigDecimal("10.005"), BigDecimal.ZERO }) {
            setUp();
            party("0423810475", "ext-1", 1, 1, 1, true);
            party("0423810477", "ext-3", 3, 3, 2, true);
            assertEquals(PaymentHubError.ExtValidationError.getErrorCode(),
                    service.transfer("redbank", PAYER, PAYEE, amount, "USD", "tx-14").errorCode(), amount.toString());
            fineract.verify();
        }
    }

    @Test
    void theTransferIsDatedInTheTenantsZone() {
        Tenant adelaide = new Tenant();
        adelaide.setTimezone("Australia/Adelaide");
        // 23:30 UTC on the 29th is already the 30th in Adelaide (UTC+10:30)
        OnUsTransferService late = new OnUsTransferService(null, null, new TenantProperties(),
                Clock.fixed(Instant.parse("2026-11-29T23:30:00Z"), ZoneOffset.UTC), 0);
        assertEquals("30 November 2026", late.transferDate(adelaide));
        assertEquals("29 November 2026", late.transferDate(new Tenant()));
    }
}
