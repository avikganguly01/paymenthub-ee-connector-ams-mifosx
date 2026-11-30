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

import com.fasterxml.jackson.databind.ObjectMapper;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mifos.connector.ams.onus.OnUsTransferService.Party;
import org.mifos.connector.ams.onus.OnUsTransferService.Result;
import org.mifos.connector.ams.properties.AmsLocalProperties;
import org.mifos.connector.ams.properties.Tenant;
import org.mifos.connector.ams.properties.TenantProperties;
import org.mifos.connector.ams.tenant.TenantService;
import org.mifos.connector.common.exception.PaymentHubError;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.ExpectedCount;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.HttpServerErrorException;
import org.springframework.web.client.RestTemplate;

/** The on-us transfer against a mocked Fineract (PHEE-488). */
class OnUsTransferServiceTest {

    private static final String F = "http://fineract/fineract-provider/api/v1";
    private static final Party PAYER = new Party("MSISDN", "0423810475");
    private static final Party PAYEE = new Party("MSISDN", "0423810477");

    private MockRestServiceServer fineract;
    private OnUsTransferService service;

    @BeforeEach
    void setUp() {
        RestTemplate restTemplate = new RestTemplate();
        fineract = MockRestServiceServer.bindTo(restTemplate).build();
        TenantService tenants = mock(TenantService.class);
        when(tenants.getHeaders(anyString()))
                .thenAnswer(a -> Map.of("Fineract-Platform-TenantId", a.getArgument(0), "Authorization", "Basic x"));
        AmsLocalProperties properties = new AmsLocalProperties("1.2", true, "k", "p", false, null, null,
                new AmsLocalProperties.Account("/savingsaccounts", null, null, "http://fineract", "/fineract-provider/api/v1"), null, null);
        Tenant redbank = new Tenant();
        redbank.setName("redbank");
        redbank.setClosedLoop(true);
        Tenant greenbank = new Tenant();
        greenbank.setName("greenbank");
        TenantProperties tenantProperties = new TenantProperties();
        tenantProperties.setTenants(List.of(redbank, greenbank));
        service = new OnUsTransferService(restTemplate, tenants, properties, new ObjectMapper(), tenantProperties,
                Clock.fixed(Instant.parse("2026-11-30T10:00:00Z"), ZoneOffset.UTC));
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
                .andExpect(header(OnUsTransferService.IDEMPOTENCY_KEY_HEADER, "tx-1")).andExpect(jsonPath("$.fromAccountId").value(1))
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
        fineract.expect(requestTo(F + "/interoperation/parties/MSISDN/0495822412")).andRespond(withStatus(HttpStatus.NOT_FOUND));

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
        fineract.expect(requestTo(F + "/interoperation/parties/MSISDN/0495822412")).andRespond(withStatus(HttpStatus.NOT_FOUND));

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
    void aFineractServerErrorIsThrown_soTheJobIsRetried() {
        party("0423810475", "ext-1", 1, 1, 1, true);
        party("0423810477", "ext-3", 3, 3, 2, true);
        fineract.expect(ExpectedCount.once(), requestTo(F + "/accounttransfers")).andRespond(withServerError());

        assertThrows(HttpServerErrorException.class, () -> service.transfer("redbank", PAYER, PAYEE, BigDecimal.ONE, "USD", "tx-7"));
    }
}
