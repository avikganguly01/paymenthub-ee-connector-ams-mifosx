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

    /**
     * PHEE-505: Fineract refusing the connection was answered 400 with no body, which account-mapper's validator read
     * as "account not valid". The account-status check answers 503 instead.
     */
    @Test
    void anAccountStatusCheckThatCannotReachFineractIsAnswered503() {
        Exchange e = lookedUp(null, null);
        e.setProperty(AccountsRouteBuilder.ANSWER_AMS_UNREACHABLE, true);

        boolean recorded = AccountsRouteBuilder.recordAmsUnreachable(e,
                new RuntimeException("ConnectException invoking http://fineract", new java.net.ConnectException("Connection refused")));

        assertThat(recorded).isTrue();
        assertThat(AccountsRouteBuilder.noAccount(e)).isTrue();
        AccountsRouteBuilder.answerNoAccount(e);
        assertThat(e.getIn().getHeader(Exchange.HTTP_RESPONSE_CODE)).isEqualTo(503);
        assertThat(e.getIn().getBody(String.class)).contains("could not be reached").doesNotContain("0999999999");
    }

    /** Other callers of the lookup (transfers, quotes) aren't flagged: their failure fails the exchange, as before. */
    @Test
    void anotherCallersFailureIsNotRecorded() {
        Exchange e = lookedUp(null, null);

        assertThat(AccountsRouteBuilder.recordAmsUnreachable(e, new RuntimeException("refused"))).isFalse();
        assertThat(e.getIn().getHeader(Exchange.HTTP_RESPONSE_CODE)).isNull();
    }
}
