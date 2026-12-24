package org.mifos.connector.ams.zeebe;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.List;
import org.mifos.connector.common.channel.dto.TransactionChannelRequestDTO;
import org.mifos.connector.common.gsma.dto.CustomData;
import org.mifos.connector.common.gsma.dto.GsmaTransfer;
import org.mifos.connector.common.mojaloop.dto.MoneyData;
import org.mifos.connector.common.mojaloop.dto.Party;
import org.mifos.connector.common.mojaloop.dto.PartyIdInfo;
import org.mifos.connector.common.mojaloop.type.IdentifierType;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

@Component
public class ZeebeUtil {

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

    public static String getCurrentDate(String requestedDate, String dateFormat) {
        String dateFormatGiven = "yyyy-MM-dd'T'HH:mm:ss.SSSXXX";
        LocalDateTime datetime = LocalDateTime.parse(requestedDate, DateTimeFormatter.ofPattern(dateFormatGiven));
        String newDate = datetime.format(DateTimeFormatter.ofPattern(dateFormat));
        return newDate;
    }

    /** The configured prefix the account number starts with, or "". */
    public String accountPrefix(String accountNo) {
        return accountPrefixes.stream().filter(accountNo::startsWith).findFirst().orElse("");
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
