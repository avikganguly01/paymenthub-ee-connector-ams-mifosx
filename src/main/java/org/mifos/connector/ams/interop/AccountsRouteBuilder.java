package org.mifos.connector.ams.interop;

import static org.mifos.connector.ams.camel.config.CamelProperties.CLIENT_ID;
import static org.mifos.connector.ams.camel.config.CamelProperties.IS_ERROR_SET_MANUALLY;
import static org.mifos.connector.ams.zeebe.ZeebeVariables.ERROR_CODE;
import static org.mifos.connector.ams.zeebe.ZeebeVariables.EXTERNAL_ACCOUNT_ID;
import static org.mifos.connector.ams.zeebe.ZeebeVariables.PARTY_ID;
import static org.mifos.connector.ams.zeebe.ZeebeVariables.PARTY_ID_TYPE;
import static org.mifos.connector.ams.zeebe.ZeebeVariables.TENANT_ID;

import org.apache.camel.Exchange;
import org.apache.camel.LoggingLevel;
import org.apache.camel.builder.RouteBuilder;
import org.apache.camel.model.dataformat.JsonLibrary;
import org.json.JSONObject;
import org.mifos.connector.ams.properties.AmsLocalProperties;
import org.mifos.connector.common.ams.dto.ClientData;
import org.mifos.connector.common.ams.dto.Customer;
import org.mifos.connector.common.ams.dto.InteropAccountDTO;
import org.mifos.connector.common.ams.dto.ProductInstance;
import org.mifos.connector.common.exception.PaymentHubError;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

@Component
public class AccountsRouteBuilder extends RouteBuilder {

    private static final Logger LOG = LoggerFactory.getLogger(AccountsRouteBuilder.class);

    @Autowired(required = false)
    private AmsService amsService;
    @Autowired
    private AmsLocalProperties amsLocalProperties;

    @Override
    public void configure() {
        from("rest:GET:/ams/accounts/{IdentifierType}/{IdentifierId}/status").id("ams-connector-account-management-status-check")
                .log(LoggingLevel.INFO, "##ams-connector-account-management-status-check").process(e -> {
                    String IdentifierType = e.getIn().getHeader("IdentifierType", String.class);
                    String IdentifierId = e.getIn().getHeader("IdentifierId", String.class);
                    String tenantId = e.getIn().getHeader("Platform-TenantId", String.class);
                    e.setProperty(PARTY_ID_TYPE, IdentifierType);
                    e.setProperty(PARTY_ID, IdentifierId);
                    e.setProperty(TENANT_ID, tenantId);
                    e.setProperty(ANSWER_AMS_UNREACHABLE, true);
                })
                .log(LoggingLevel.INFO,
                        "##ams-connector-account-management-status-check: ${exchangeProperty." + PARTY_ID_TYPE
                                + "} with value: ${exchangeProperty." + PARTY_ID + "}")
                .to("direct:get-external-account").filter(AccountsRouteBuilder::noAccount).process(AccountsRouteBuilder::answerNoAccount)
                .stop().end().process(amsService::getSavingsAccount).unmarshal().json(JsonLibrary.Jackson, InteropAccountDTO.class)
                .process(e -> {
                    InteropAccountDTO account = e.getIn().getBody(InteropAccountDTO.class);
                    JSONObject response = new JSONObject();
                    response.put("accountStatus", account.getStatus().getCode());
                    response.put("subStatus", account.getSubStatus().getCode());
                    response.put("lei", "");
                    e.getIn().setBody(response.toString());
                });
        // @formatter:off
        from("rest:GET:/ams/accounts/{IdentifierType}/{IdentifierId}/accountname")
                .id("ams-connector-account-management-get-name")
                .log(LoggingLevel.INFO, "##ams-connector-account-management-get-name")
                .process(e -> {
                    String IdentifierType = e.getIn().getHeader("IdentifierType", String.class);
                    String IdentifierId = e.getIn().getHeader("IdentifierId", String.class);
                    String tenantId = e.getIn().getHeader("Platform-TenantId", String.class);
                    e.setProperty(PARTY_ID_TYPE, IdentifierType);
                    e.setProperty(PARTY_ID,IdentifierId);
                    e.setProperty(TENANT_ID, tenantId);
                })
                .log(LoggingLevel.INFO, "##ams-connector-account-management-status-check: ${exchangeProperty." + PARTY_ID_TYPE + "} with value: ${exchangeProperty." + PARTY_ID + "}")
                .to("direct:get-external-account").filter(AccountsRouteBuilder::noAccount).process(AccountsRouteBuilder::answerNoAccount).stop().end()
                .process(amsService::getSavingsAccount)
                .choice()
                    .when(e -> "1.2".equals(amsLocalProperties.version()))
                        .unmarshal().json(JsonLibrary.Jackson, InteropAccountDTO.class)
                        .process(e -> e.setProperty(CLIENT_ID, e.getIn().getBody(InteropAccountDTO.class).getClientId()))
                        .process(amsService::getClientImage)
                        .process(e -> e.setProperty("client_image", e.getIn().getBody(String.class)))
                        .process(amsService::getClient)
                        .unmarshal().json(JsonLibrary.Jackson, ClientData.class)
                        .process(e -> {
                            ClientData customer = e.getIn().getBody(ClientData.class);
                            JSONObject response = new JSONObject();
                            JSONObject name = new JSONObject();
                            name.put("title", "");
                            name.put("firstName", customer.getFirstname());
                            name.put("middleName", customer.getMiddlename());
                            name.put("lastName", customer.getLastname());
                            name.put("fullName", customer.getFullname());
                            name.put("nativeName", customer.getDisplayName());
                            response.put("name", name);
                            response.put("lei", "");
                            response.put("image", e.getProperty("client_image"));
                            e.getIn().setBody(response.toString());
                        })
                    .endChoice()
                    .otherwise() // cn
                        .unmarshal().json(JsonLibrary.Jackson, ProductInstance.class)
                            .process(e -> e.setProperty(CLIENT_ID, e.getIn().getBody(ProductInstance.class).getCustomerIdentifier()))
                        .process(amsService::getClient)
                        .unmarshal().json(JsonLibrary.Jackson, Customer.class)
                        .process(e -> {
                            Customer customer = e.getIn().getBody(Customer.class);
                            JSONObject response = new JSONObject();
                            JSONObject name = new JSONObject();
                            name.put("title","");
                            name.put("firstName", "");
                            name.put("middleName", "");
                            name.put("lastName", customer.getSurname());
                            name.put("fullName", customer.getGivenName());
                            name.put("nativeName", customer.getGivenName());
                            response.put("name", name);
                            response.put("lei", "");
                            e.getIn().setBody(response.toString());
                        })
                    .endChoice()
                .end();
        from("rest:GET:/ams/accounts/{IdentifierType}/{IdentifierId}/balance")
                .id("ams-connector-account-management-balance-check")
                .log(LoggingLevel.INFO, "## ams-connector-account-management-balance-check")
                .process(e -> {
                    String IdentifierType = e.getIn().getHeader("IdentifierType", String.class);
                    String IdentifierId = e.getIn().getHeader("IdentifierId", String.class);
                    String tenantId = e.getIn().getHeader("Platform-TenantId", String.class);
                    e.setProperty(PARTY_ID_TYPE, IdentifierType);
                    e.setProperty(PARTY_ID,IdentifierId);
                    e.setProperty(TENANT_ID, tenantId);
                })
                .log(LoggingLevel.INFO, "##ams-connector-account-management-status-check: ${exchangeProperty." + PARTY_ID_TYPE + "} with value: ${exchangeProperty." + PARTY_ID + "}")
                .to("direct:get-external-account").filter(AccountsRouteBuilder::noAccount).process(AccountsRouteBuilder::answerNoAccount).stop().end()
                .process(amsService::getSavingsAccount)
                .unmarshal().json(JsonLibrary.Jackson, InteropAccountDTO.class)
                .process(e -> {
                    InteropAccountDTO account = e.getIn().getBody(InteropAccountDTO.class);
                    JSONObject response = new JSONObject();
                    response.put("currentBalance", account.getAccountBalance().toString());
                    response.put("availableBalance", account.getAvailableBalance().toString());
                    response.put("reservedBalance",  "");
                    response.put("unclearedBalance", "");
                    response.put("currency", account.getCurrency());
                    response.put("accountStatus", account.getStatus().getCode());
                    e.getIn().setBody(response.toString());
                });
        from("rest:GET:/ams/accounts/{IdentifierType}/{IdentifierId}/transactions")
                .id("ams-connector-account-management-get-transactions")
                .log(LoggingLevel.INFO, "## ams-connector-account-management-get-transactions")
                .process(e -> {
                    String IdentifierType = e.getIn().getHeader("IdentifierType", String.class);
                    String IdentifierId = e.getIn().getHeader("IdentifierId", String.class);
                    String tenantId = e.getIn().getHeader("Platform-TenantId", String.class);
                    e.setProperty(PARTY_ID_TYPE, IdentifierType);
                    e.setProperty(PARTY_ID,IdentifierId);
                    e.setProperty(TENANT_ID, tenantId);
                })
                .log(LoggingLevel.INFO, "##ams-connector-account-management-status-check: ${exchangeProperty." + PARTY_ID_TYPE + "} with value: ${exchangeProperty." + PARTY_ID + "}")
                .to("direct:get-external-account").filter(AccountsRouteBuilder::noAccount).process(AccountsRouteBuilder::answerNoAccount).stop().end()
                .process(amsService::getSavingsAccountsTransactions)
                .process(e -> {
                    e.getIn().setBody(e.getIn().getBody());
                });
                /*.
                .unmarshal().json(JsonLibrary.Jackson, List.class)
                .process(e -> {
                    List<InteropTransactionData> transactions = e.getIn().getBody(List.class);
                    JSONArray response =
                    e.getIn().setBody(response.toString());
                });*/
        from("rest:GET:/ams/accounts/{IdentifierType}/{IdentifierId}/statemententries")
                .id("account-management-get-statemententries")
                .log(LoggingLevel.INFO, "## account-management-get-statemententries")
                .process(e -> {
                    String IdentifierType = e.getIn().getHeader("IdentifierType", String.class);
                    String IdentifierId = e.getIn().getHeader("IdentifierId", String.class);
                    String tenantId = e.getIn().getHeader("Platform-TenantId", String.class);
                })
                .setBody(constant(null));
    }

    /**
     * Set by the account-status route: a lookup that can't reach Fineract is answered 503 (see
     * {@link #recordAmsUnreachable}).
     */
    static final String ANSWER_AMS_UNREACHABLE = "answerAmsUnreachable";

    /**
     * A failed call to Fineract during an account-status check: the shared error handler answered it 400 with no body,
     * so account-mapper's validator read "connection refused" as "this payee's account is not valid", and a Fineract
     * outage reported every payee in a batch as not found. The check answers 503 instead: the account is unknown, not
     * rejected (PHEE-505). Only for the account-status route; other callers of the lookup fail as before.
     *
     * @return whether the failure was recorded (the caller then clears it); false leaves it to fail the exchange
     */
    static boolean recordAmsUnreachable(Exchange e, Exception failure) {
        if (!Boolean.TRUE.equals(e.getProperty(ANSWER_AMS_UNREACHABLE))) {
            return false;
        }
        Throwable root = failure;
        for (int depth = 0; root.getCause() != null && root.getCause() != root && depth < 10; depth++) {
            root = root.getCause();
        }
        LOG.warn("Account-status check for {}: Fineract could not be reached ({}: {})", e.getProperty(PARTY_ID_TYPE),
                failure.getClass().getSimpleName(), root.getClass().getSimpleName());
        e.getIn().setHeader(Exchange.HTTP_RESPONSE_CODE, 503);
        e.setProperty(IS_ERROR_SET_MANUALLY, true);
        return true;
    }

    /** Whether the identifier lookup found no account. */
    static boolean noAccount(Exchange e) {
        return e.getProperty(EXTERNAL_ACCOUNT_ID) == null;
    }

    /**
     * Answers a request whose identifier names no account: the lookup's own error status, else 404; an unknown tenant
     * 400, so only an unknown account is 404. It went on to read the account with no ID and answered 500 with a
     * NullPointerException, so a caller couldn't tell an unknown account from a failure (PHEE-486).
     */
    static void answerNoAccount(Exchange e) {
        JSONObject response = new JSONObject();
        int status;
        if (PaymentHubError.PayeeFspNotConfigured.getErrorCode().equals(e.getProperty(ERROR_CODE))) {
            status = 400;
            response.put("errorDescription", "Unknown tenant " + e.getIn().getHeader("Platform-TenantId"));
        } else {
            Integer lookup = e.getIn().getHeader(Exchange.HTTP_RESPONSE_CODE, Integer.class);
            status = lookup != null && lookup >= 400 ? lookup : 404;
            // a 5xx means the lookup couldn't be made, not that there is no account (PHEE-505)
            response.put("errorDescription", status >= 500 ? "The account management system could not be reached"
                    : "No account for " + e.getProperty(PARTY_ID_TYPE) + " " + e.getProperty(PARTY_ID));
        }
        response.put("errorCode", status);
        e.getIn().setHeader(Exchange.HTTP_RESPONSE_CODE, status);
        e.getIn().setHeader(Exchange.CONTENT_TYPE, "application/json");
        e.getIn().setBody(response.toString());
    }
}
