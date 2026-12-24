package org.mifos.connector.ams.api;

import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.mifos.connector.ams.fineract.FineractClient;
import org.mifos.connector.ams.tenant.TenantNotExistException;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClientResponseException;

/** PHEE-486: an identifier with no account was answered 500 with a NullPointerException. */
class AccountsNoAccountTest {

    private final FineractClient fineract = mock(FineractClient.class);

    private ResultActions ask(String what) throws Exception {
        return MockMvcBuilders.standaloneSetup(new AccountController(fineract)).build()
                .perform(get("/ams/accounts/MSISDN/0999999999/" + what).header("Platform-TenantId", "nosuchbank"));
    }

    private void lookupFails(RuntimeException failure) {
        when(fineract.accountId(any(), any(), any())).thenThrow(failure);
    }

    @Test
    void anUnknownIdentifierIsAnswered404() throws Exception {
        when(fineract.accountId("nosuchbank", "MSISDN", "0999999999")).thenReturn(Optional.empty());

        ask("balance").andExpect(status().isNotFound()).andExpect(content().string(containsString("No account for MSISDN 0999999999")));
    }

    @Test
    void aFailedLookupKeepsItsStatus() throws Exception {
        lookupFails(new RestClientResponseException("", 503, "", null, null, null));

        ask("balance").andExpect(status().isServiceUnavailable());
    }

    @Test
    void anUnknownTenantIsAnswered400_notAsAnUnknownAccount() throws Exception {
        lookupFails(new TenantNotExistException(""));

        ask("balance").andExpect(status().isBadRequest()).andExpect(content().string(containsString("Unknown tenant nosuchbank")));
    }

    /**
     * PHEE-505: Fineract refusing the connection was answered 400 with no body, which account-mapper's validator read
     * as "account not valid". The account-status check answers 503 instead.
     */
    @Test
    void anAccountStatusCheckThatCannotReachFineractIsAnswered503() throws Exception {
        lookupFails(new ResourceAccessException(""));

        ask("status").andExpect(status().isServiceUnavailable()).andExpect(content().string(containsString("could not be reached")))
                .andExpect(content().string(not(containsString("0999999999"))));
        ask("balance").andExpect(status().isBadRequest());
    }
}
