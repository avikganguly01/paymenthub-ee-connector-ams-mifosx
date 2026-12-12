package org.mifos.connector.ams.onus;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.math.BigDecimal;
import java.util.HashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.mifos.connector.ams.onus.OnUsTransferService.Party;
import org.mifos.connector.ams.onus.OnUsTransferService.Result;

/** The variables the payer flow branches on (PHEE-486). */
class OnUsTransferJobTest {

    private static final String REQUEST = "{\"payer\":{\"partyIdInfo\":{\"partyIdType\":\"MSISDN\",\"partyIdentifier\":\"0423810475\"}},"
            + "\"payee\":{\"partyIdInfo\":{\"partyIdType\":\"MSISDN\",\"partyIdentifier\":\"0423810477\"}},"
            + "\"amount\":{\"amount\":\"12.50\",\"currency\":\"USD\"}}";

    private final OnUsTransferService service = mock(OnUsTransferService.class);
    private final OnUsTransferJob job = new OnUsTransferJob(service, new ObjectMapper());

    private static Map<String, Object> variables() {
        Map<String, Object> v = new HashMap<>();
        v.put("tenantId", "redbank");
        v.put("transactionId", "tx-1");
        v.put("channelRequest", REQUEST);
        v.put("destinationFspId", "greenbank");
        return v;
    }

    private void answer(Result result) {
        when(service.transfer(eq("redbank"), eq(new Party("MSISDN", "0423810475")), eq(new Party("MSISDN", "0423810477")),
                eq(new BigDecimal("12.50")), eq("USD"), eq("tx-1"))).thenReturn(result);
    }

    @Test
    void paidOnUs_thePayeeFspIsThePayersBank() throws Exception {
        answer(Result.paid(42L));
        Map<String, Object> out = job.handle(variables());
        assertEquals(false, out.get("onUsTransferFailed"));
        assertEquals("redbank", out.get("destinationFspId"));
        assertEquals(42L, out.get("onUsTransferId"));
        assertFalse(out.containsKey("errorInformation"));
    }

    @Test
    void notACustomer_atABankThatUsesTheSwitch_goesOffUsWithNoError() throws Exception {
        answer(Result.notACustomer("redbank", false));
        Map<String, Object> out = job.handle(variables());
        assertEquals(true, out.get("onUsTransferFailed"));
        assertEquals(true, out.get("offUsAllowed"));
        assertFalse(out.containsKey("errorCode"));
        assertFalse(out.containsKey("errorInformation"));
        assertFalse(out.containsKey("destinationFspId"));
    }

    private static Map<String, Object> variablesWithMode(String mode) {
        Map<String, Object> v = variables();
        v.put("channelRequest", REQUEST.substring(0, REQUEST.length() - 1)
                + ",\"extensionList\":{\"extension\":[{\"key\":\"paymentMode\",\"value\":\"" + mode + "\"}]}}");
        return v;
    }

    @Test
    void aClosedLoopRow_isNeverSentOffUs_evenWhereTheBankUsesTheSwitch() throws Exception {
        answer(Result.notACustomer("redbank", false));
        Map<String, Object> out = job.handle(variablesWithMode("closedloop"));
        assertEquals(true, out.get("onUsTransferFailed"));
        assertEquals(false, out.get("offUsAllowed"));
        assertEquals(Result.notACustomer("redbank", false).errorCode(), out.get("errorCode"));
        assertEquals("A CLOSEDLOOP payment is paid only on-us, and the payee is not a customer of redbank", out.get("errorInformation"));
    }

    @Test
    void aClosedLoopRow_toACustomer_isPaidOnUs() throws Exception {
        answer(Result.paid(7L));
        Map<String, Object> out = job.handle(variablesWithMode("CLOSEDLOOP"));
        assertEquals(false, out.get("onUsTransferFailed"));
        assertEquals(7L, out.get("onUsTransferId"));
    }

    @Test
    void anotherMode_keepsTheBanksOffUsPath() throws Exception {
        answer(Result.notACustomer("redbank", false));
        Map<String, Object> out = job.handle(variablesWithMode("MOJALOOP"));
        assertEquals(true, out.get("offUsAllowed"));
        assertFalse(out.containsKey("errorCode"));
    }

    @Test
    void aRefusalCarriesItsReason_andNoOffUs() throws Exception {
        answer(Result.notACustomer("redbank", true));
        Map<String, Object> out = job.handle(variables());
        assertEquals(false, out.get("offUsAllowed"));
        assertEquals("redbank pays only its own customers, and the payee is not one", out.get("errorInformation"));
    }

    @Test
    void aMissingVariableIsNamed_andNothingIsCalled() {
        for (String name : new String[] { "tenantId", "transactionId", "channelRequest" }) {
            Map<String, Object> v = variables();
            v.remove(name);
            assertEquals("missing Zeebe variable " + name,
                    assertThrows(OnUsTransferJob.MissingVariableException.class, () -> job.handle(v)).getMessage());
        }
        Map<String, Object> noCurrency = variables();
        noCurrency.put("channelRequest", REQUEST.replace(",\"currency\":\"USD\"", ""));
        assertThrows(OnUsTransferJob.MissingVariableException.class, () -> job.handle(noCurrency));
        verifyNoInteractions(service);
    }

    @Test
    void anyOtherFailureIsLeftToZeebe() {
        when(service.transfer(any(), any(), any(), any(), any(), any())).thenThrow(new OnUsTransferService.OnUsTransferException("x", null));
        assertThrows(OnUsTransferService.OnUsTransferException.class, () -> job.handle(variables()));
    }
}
