package org.mifos.connector.ams.switching;

import static org.mifos.connector.ams.zeebe.ZeebeVariables.ACCOUNT;
import static org.mifos.connector.ams.zeebe.ZeebeVariables.ACCOUNT_CURRENCY;
import static org.mifos.connector.ams.zeebe.ZeebeVariables.ERROR_CODE;
import static org.mifos.connector.ams.zeebe.ZeebeVariables.ERROR_INFORMATION;
import static org.mifos.connector.ams.zeebe.ZeebeVariables.ERROR_PAYLOAD;
import static org.mifos.connector.ams.zeebe.ZeebeVariables.INTEROP_REGISTRATION_FAILED;
import static org.mifos.connector.ams.zeebe.ZeebeVariables.PARTY_ID;
import static org.mifos.connector.ams.zeebe.ZeebeVariables.PARTY_ID_TYPE;
import static org.mifos.connector.ams.zeebe.ZeebeVariables.PARTY_LOOKUP_FAILED;
import static org.mifos.connector.ams.zeebe.ZeebeVariables.PAYEE_PARTY_RESPONSE;
import static org.mifos.connector.ams.zeebe.ZeebeVariables.TENANT_ID;
import static org.mifos.connector.common.ams.dto.LegalForm.PERSON;
import static org.mifos.connector.common.mojaloop.type.ErrorCode.INTERNAL_SERVER_ERROR;
import static org.mifos.connector.common.worker.JobVariables.requiredAsText;
import static org.mifos.connector.common.worker.JobVariables.requiredText;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import org.mifos.connector.ams.fineract.FineractClient;
import org.mifos.connector.ams.fineract.FineractRefusedException;
import org.mifos.connector.ams.properties.AmsLocalProperties;
import org.mifos.connector.ams.properties.TenantProperties;
import org.mifos.connector.ams.tenant.TenantNotExistException;
import org.mifos.connector.ams.transfer.TransferResult;
import org.mifos.connector.common.ams.dto.ClientData;
import org.mifos.connector.common.ams.dto.EnumOptionData;
import org.mifos.connector.common.ams.dto.LegalForm;
import org.mifos.connector.common.exception.PaymentHubError;
import org.mifos.connector.common.mojaloop.dto.ComplexName;
import org.mifos.connector.common.mojaloop.dto.Party;
import org.mifos.connector.common.mojaloop.dto.PartyIdInfo;
import org.mifos.connector.common.mojaloop.dto.PersonalInfo;
import org.mifos.connector.common.mojaloop.type.IdentifierType;
import org.mifos.connector.common.worker.CannotRetryException;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestClientResponseException;

/** Who a phone number or another identifier belongs to, and which account it is registered to. */
@Service
public class Parties {

    private final FineractClient fineract;
    private final AmsLocalProperties ams;
    private final TenantProperties tenants;
    private final TransferResult result;
    private final ObjectMapper json;
    private final boolean registrationEnabled;

    public Parties(FineractClient fineract, AmsLocalProperties ams, TenantProperties tenants, TransferResult result, ObjectMapper json,
            @Value("${interop-party-registration.enabled}") boolean registrationEnabled) {
        this.fineract = fineract;
        this.ams = ams;
        this.tenants = tenants;
        this.result = result;
        this.json = json;
        this.registrationEnabled = registrationEnabled;
    }

    /** {@code bank} is the one this worker serves. */
    public Map<String, Object> lookup(Map<String, Object> variables, String bank) throws JsonProcessingException {
        String idType = requiredText(variables, PARTY_ID_TYPE);
        String id = requiredText(variables, PARTY_ID);
        if (!ams.enabled()) {
            return found(requiredText(variables, TENANT_ID), idType, id, new Party(null));
        }
        Object payeeBank = variables.get("payeeTenantId");
        if (payeeBank == null) {
            throw new CannotRetryException("Missing job variable payeeTenantId");
        }
        String tenant = bank.equalsIgnoreCase(payeeBank.toString()) ? payeeBank.toString() : requiredText(variables, TENANT_ID);
        try {
            Optional<String> account = fineract.accountId(tenant, idType, id);
            if (account.isEmpty()) {
                return refused(PaymentHubError.PayerNotFound);
            }
            ClientData client = fineract.client(tenant, fineract.account(tenant, account.get()).getClientId());
            return found(tenant, idType, id, named(client));
        } catch (TenantNotExistException unknownBank) {
            return refused(PaymentHubError.PayeeFspNotConfigured);
        } catch (FineractRefusedException refusal) {
            return refused(PaymentHubError.PayerNotFound);
        }
    }

    /** For a lookup that got no clear answer. */
    public Map<String, Object> lookupFailed(Map<String, Object> variables) {
        return Map.of(PARTY_LOOKUP_FAILED, true, ERROR_INFORMATION, serverError((String) variables.get(ERROR_INFORMATION)));
    }

    public Map<String, Object> register(Map<String, Object> variables) throws JsonProcessingException {
        if (!registrationEnabled) {
            return Map.of(ACCOUNT_CURRENCY, "USD", INTEROP_REGISTRATION_FAILED, false);
        }
        if (!ams.enabled()) {
            return Map.of(ACCOUNT_CURRENCY, "TZS");
        }
        String tenant = requiredText(variables, TENANT_ID);
        String idType = requiredText(variables, PARTY_ID_TYPE);
        String id = requiredText(variables, PARTY_ID);
        String number = requiredAsText(variables, ACCOUNT);
        String currency = null;
        try {
            String accounts = fineract.savingsAccounts(tenant);
            JsonNode account = null;
            for (JsonNode candidate : json.readTree(accounts).required("pageItems")) {
                if (number.equals(candidate.path("accountNo").asText())) {
                    account = candidate;
                    break;
                }
            }
            if (account == null) {
                return registrationRefused(variables, 404, accounts, currency);
            }
            currency = account.required("currency").required("code").asText();
            String accountId = account.required("externalId").asText();
            Optional<String> holder = fineract.accountId(tenant, idType, id);
            if (!holder.equals(Optional.of(accountId))) {
                if (holder.isPresent()) {
                    fineract.removeIdentifier(tenant, idType, id);
                }
                fineract.addIdentifier(tenant, idType, id, accountId);
            }
        } catch (TenantNotExistException unknownBank) {
            return registrationFailed(PaymentHubError.PayeeFspNotConfigured.getErrorDescription());
        } catch (FineractRefusedException refusal) {
            RestClientResponseException answer = (RestClientResponseException) refusal.getCause();
            return registrationRefused(variables, refusal.error().status(), answer.getResponseBodyAsString(), currency);
        }
        return Map.of(INTEROP_REGISTRATION_FAILED, false, ACCOUNT_CURRENCY, currency);
    }

    public Map<String, Object> registrationFailed(Map<String, Object> variables) {
        return registrationFailed((String) variables.get(ERROR_INFORMATION));
    }

    private static Map<String, Object> registrationFailed(String description) {
        return Map.of(INTEROP_REGISTRATION_FAILED, true, ERROR_INFORMATION, serverError(description));
    }

    private static Map<String, Object> registrationRefused(Map<String, Object> variables, int status, String answer, String currency) {
        Map<String, Object> failed = new HashMap<>(registrationFailed(
                "Invalid responseCode %d at interop identifier registration, partyIdType: %s partyId: %s account: %s\nExchange:\n%s"
                        .formatted(status, variables.get(PARTY_ID_TYPE), variables.get(PARTY_ID), variables.get(ACCOUNT), answer)));
        failed.put(ACCOUNT_CURRENCY, currency);
        return failed;
    }

    private static String serverError(String description) {
        return SwitchError.json(String.valueOf(INTERNAL_SERVER_ERROR.getCode()), description);
    }

    private Map<String, Object> refused(PaymentHubError error) {
        Map<String, Object> failed = result.error(Map.of(ERROR_CODE, error.getErrorCode(), ERROR_INFORMATION, error.getErrorDescription(),
                ERROR_PAYLOAD, error.getErrorDescription()));
        failed.put(PARTY_LOOKUP_FAILED, true);
        return failed;
    }

    private Map<String, Object> found(String tenant, String idType, String id, Party party) throws JsonProcessingException {
        party.setPartyIdInfo(new PartyIdInfo(IdentifierType.valueOf(idType), id, null, tenants.getTenant(tenant).getFspId()));
        return Map.of(PAYEE_PARTY_RESPONSE, json.writeValueAsString(party));
    }

    /** A person has a name in parts, a business one name. */
    private static Party named(ClientData client) {
        Party party = new Party(null);
        EnumOptionData legalForm = client.getLegalForm();
        if (legalForm != null
                && (legalForm.getValue() == null || !PERSON.equals(LegalForm.valueOf(legalForm.getValue().toUpperCase(Locale.ROOT))))) {
            party.setName(client.getFullname());
            return party;
        }
        ComplexName name = new ComplexName();
        name.setFirstName(client.getFirstname());
        name.setLastName(client.getLastname());
        if (client.getMiddlename() != null && client.getMiddlename().length() > 1) {
            name.setMiddleName(client.getMiddlename());
        }
        PersonalInfo person = new PersonalInfo();
        person.setDateOfBirth(client.getDateOfBirth() != null ? client.getDateOfBirth().toString() : null);
        person.setComplexName(name);
        party.setPersonalInfo(person);
        return party;
    }
}
