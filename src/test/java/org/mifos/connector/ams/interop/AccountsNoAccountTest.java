package org.mifos.connector.ams.interop;

import static org.assertj.core.api.Assertions.assertThat;

import org.apache.camel.Exchange;
import org.apache.camel.impl.DefaultCamelContext;
import org.apache.camel.support.DefaultExchange;
import org.junit.jupiter.api.Test;

/** PHEE-486: an identifier with no account was answered 500 with a NullPointerException. */
class AccountsNoAccountTest {

    private static Exchange lookedUp(Integer lookupStatus, String accountId) {
        Exchange e = new DefaultExchange(new DefaultCamelContext());
        e.setProperty("partyIdType", "MSISDN");
        e.setProperty("partyId", "0999999999");
        e.getIn().setHeader(Exchange.HTTP_RESPONSE_CODE, lookupStatus);
        if (accountId != null) {
            e.setProperty("externalAccountId", accountId);
        }
        return e;
    }

    @Test
    void anUnknownIdentifierIsAnswered404() {
        Exchange e = lookedUp(404, null);

        assertThat(AccountsRouteBuilder.noAccount(e)).isTrue();
        AccountsRouteBuilder.answerNoAccount(e);

        assertThat(e.getIn().getHeader(Exchange.HTTP_RESPONSE_CODE)).isEqualTo(404);
        assertThat(e.getIn().getBody(String.class)).contains("No account for MSISDN 0999999999");
    }

    @Test
    void aFailedLookupKeepsItsStatus_andAFoundAccountGoesOn() {
        Exchange failed = lookedUp(503, null);
        AccountsRouteBuilder.answerNoAccount(failed);
        assertThat(failed.getIn().getHeader(Exchange.HTTP_RESPONSE_CODE)).isEqualTo(503);

        assertThat(AccountsRouteBuilder.noAccount(lookedUp(200, "abc-123"))).isFalse();
    }

    @Test
    void anUnknownTenantIsAnswered400_notAsAnUnknownAccount() {
        Exchange e = lookedUp(404, null);
        e.setProperty("errorCode", org.mifos.connector.common.exception.PaymentHubError.PayeeFspNotConfigured.getErrorCode());
        e.getIn().setHeader("Platform-TenantId", "nosuchbank");

        AccountsRouteBuilder.answerNoAccount(e);

        assertThat(e.getIn().getHeader(Exchange.HTTP_RESPONSE_CODE)).isEqualTo(400);
        assertThat(e.getIn().getBody(String.class)).contains("Unknown tenant nosuchbank");
    }
}
