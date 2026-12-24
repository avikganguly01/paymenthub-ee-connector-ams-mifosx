package org.mifos.connector.ams.zeebe;

import static org.mifos.connector.ams.camel.config.CamelProperties.TRANSACTION_ROLE;
import static org.mifos.connector.ams.zeebe.ZeebeVariables.ACCOUNT_NUMBER;
import static org.mifos.connector.ams.zeebe.ZeebeVariables.CHANNEL_REQUEST;
import static org.mifos.connector.ams.zeebe.ZeebeVariables.EXTERNAL_ACCOUNT_ID;
import static org.mifos.connector.ams.zeebe.ZeebeVariables.PARTY_ID;
import static org.mifos.connector.ams.zeebe.ZeebeVariables.PARTY_ID_TYPE;
import static org.mifos.connector.ams.zeebe.ZeebeVariables.REQUESTED_DATE;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Map;
import org.apache.camel.Exchange;
import org.mifos.connector.common.ams.dto.LoanRepaymentDTO;
import org.mifos.connector.common.channel.dto.TransactionChannelRequestDTO;
import org.mifos.connector.common.gsma.dto.CustomData;
import org.mifos.connector.common.gsma.dto.GsmaTransfer;
import org.mifos.connector.common.mojaloop.dto.FspMoneyData;
import org.mifos.connector.common.mojaloop.dto.MoneyData;
import org.mifos.connector.common.mojaloop.dto.Party;
import org.mifos.connector.common.mojaloop.dto.PartyIdInfo;
import org.mifos.connector.common.mojaloop.dto.TransactionType;
import org.mifos.connector.common.mojaloop.type.IdentifierType;
import org.mifos.connector.common.mojaloop.type.InitiatorType;
import org.mifos.connector.common.mojaloop.type.Scenario;
import org.mifos.connector.common.mojaloop.type.TransactionRole;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

@Component
public class ZeebeUtil {

    private static Logger logger = LoggerFactory.getLogger(ZeebeUtil.class);

    /**
     * The mapper configured in AmsConnectorApplication, not a fresh one. A private ObjectMapper here parsed and wrote
     * the same JSON with different rules than the rest of the connector: it kept null fields that the configured mapper
     * drops, and it failed on unknown properties where the configured mapper ignores them.
     */
    private final ObjectMapper objectMapper;

    private final List<String> accountPrefixes;

    public ZeebeUtil(ObjectMapper objectMapper, @Value("#{'${accountPrefixes}'.split(',')}") List<String> accountPrefixes) {
        this.objectMapper = objectMapper;
        this.accountPrefixes = accountPrefixes;
    }

    public static void zeebeVariablesToCamelProperties(Map<String, Object> variables, Exchange exchange, String... names) {
        exchange.setProperty("zeebeVariables", variables);

        for (String name : names) {
            Object value = variables.get(name);
            if (value == null) {
                logger.error("failed to find Zeebe variable name {}", name);
            } else {
                exchange.setProperty(name, value);
            }
        }
    }

    public static Map<String, Object> zeebeVariablesFrom(Exchange exchange) {
        return exchange.getProperty("zeebeVariables", Map.class);
    }

    public <T> T zeebeVariable(Exchange exchange, String name, Class<T> clazz) throws Exception {
        Object content = zeebeVariablesFrom(exchange).get(name);
        if (content instanceof Map) {
            return objectMapper.readValue(objectMapper.writeValueAsString(content), clazz);
        }
        return (T) content;
    }

    public static String getCurrentDate(String requestedDate, String dateFormat) {
        String dateFormatGiven = "yyyy-MM-dd'T'HH:mm:ss.SSSXXX";
        LocalDateTime datetime = LocalDateTime.parse(requestedDate, DateTimeFormatter.ofPattern(dateFormatGiven));
        String newDate = datetime.format(DateTimeFormatter.ofPattern(dateFormat));
        return newDate;
    }

    public static LoanRepaymentDTO setLoanRepaymentBody(Exchange exchange) {
        String dateFormat = "dd MMMM yyyy";
        LoanRepaymentDTO loanRepaymentDTO = new LoanRepaymentDTO();
        loanRepaymentDTO.setDateFormat(dateFormat);
        loanRepaymentDTO.setLocale("en");
        loanRepaymentDTO.setTransactionAmount(exchange.getProperty("amount").toString());
        loanRepaymentDTO.setTransactionDate(exchange.getProperty("requestedDate").toString());
        return loanRepaymentDTO;
    }

    public static void setZeebeVariablesLoanWorker(Map<String, Object> variables, TransactionChannelRequestDTO transactionRequest) {
        TransactionType transactionType = new TransactionType();
        transactionType.setInitiator(TransactionRole.PAYEE);
        transactionType.setInitiatorType(InitiatorType.CONSUMER);
        transactionType.setScenario(Scenario.PAYMENT);
        transactionRequest.setTransactionType(transactionType);
        variables.put("initiator", transactionType.getInitiator().name());
        variables.put("initiatorType", transactionType.getInitiatorType().name());
        variables.put("scenario", transactionType.getScenario().name());
        variables.put("amount",
                new FspMoneyData(transactionRequest.getAmount().getAmountDecimal(), transactionRequest.getAmount().getCurrency()));
        variables.put("processType", "api");
    }

    public void setExchangePropertyLoan(Exchange ex, String partyId, String partyIdType, TransactionChannelRequestDTO transactionRequest,
            Map<String, Object> existingVariables) throws JsonProcessingException {
        ex.setProperty(PARTY_ID_TYPE, partyIdType);
        ex.setProperty(PARTY_ID, partyId);

        ex.setProperty(CHANNEL_REQUEST, objectMapper.writeValueAsString(transactionRequest));
        ex.setProperty(TRANSACTION_ROLE, TransactionRole.PAYEE.name());
        ex.setProperty("amount", transactionRequest.getAmount().getAmountDecimal());
        ex.setProperty(ACCOUNT_NUMBER, existingVariables.get(ACCOUNT_NUMBER));
        ex.setProperty(EXTERNAL_ACCOUNT_ID, "L");
        ex.setProperty(REQUESTED_DATE, existingVariables.get("requestedDate"));
    }

    /** The configured prefix the account number starts with, or "". */
    public String accountPrefix(String accountNo) {
        return accountPrefixes.stream().filter(accountNo::startsWith).findFirst().orElse("");
    }

    public static String getValueofKey(List<CustomData> customData, String key) {
        for (CustomData obj : customData) {
            String keyString = obj.getKey();
            if (keyString.equalsIgnoreCase(key)) {
                return obj.getValue().toString();
            }
        }
        return null;
    }

    public String convertGsmaTransfertoTransactionChannel(GsmaTransfer gsmaTransfer, Object property) throws JsonProcessingException {
        TransactionChannelRequestDTO transactionChannelRequestDTO = new TransactionChannelRequestDTO();
        String msisdn = gsmaTransfer.getPayer().get(0).getPartyIdIdentifier();
        String accountId = property.toString();

        String amount = gsmaTransfer.getAmount().trim();
        List<CustomData> customData = gsmaTransfer.getCustomData();
        String currency = gsmaTransfer.getCurrency();

        PartyIdInfo partyIdInfopayee = new PartyIdInfo(IdentifierType.ACCOUNT_ID, accountId);
        PartyIdInfo partyIdInfopayer = new PartyIdInfo(IdentifierType.MSISDN, msisdn);
        Party partyPayee = new Party(partyIdInfopayee);
        Party partyPayer = new Party(partyIdInfopayer);

        MoneyData moneyData = new MoneyData(amount, currency);

        transactionChannelRequestDTO.setAmount(moneyData);
        transactionChannelRequestDTO.setPayee(partyPayee);
        transactionChannelRequestDTO.setPayer(partyPayer);

        return objectMapper.writeValueAsString(transactionChannelRequestDTO);
    }
}
