package org.mifos.connector.ams;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.mifos.connector.ams.zeebe.ZeebeUtil;
import org.mifos.connector.common.gsma.dto.GsmaTransfer;
import org.mifos.connector.common.gsma.dto.Party;

/**
 * ZeebeUtil used to build its own {@code new ObjectMapper()} instead of the one configured in AmsConnectorApplication.
 * This test shows what that changed. It fails if ZeebeUtil goes back to a private mapper.
 */
class ZeebeUtilObjectMapperTest {

    /** The same mapper AmsConnectorApplication publishes as a bean. */
    private static ObjectMapper configuredMapper() {
        ObjectMapper objectMapper = new ObjectMapper();
        objectMapper.registerModule(new JavaTimeModule());
        objectMapper.configure(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS, false);
        return objectMapper.setSerializationInclusion(JsonInclude.Include.NON_NULL)
                .configure(DeserializationFeature.ACCEPT_SINGLE_VALUE_AS_ARRAY, true)
                .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);
    }

    private static ZeebeUtil zeebeUtil(ObjectMapper mapper) {
        return new ZeebeUtil(mapper, List.of("S", "L"));
    }

    private static GsmaTransfer gsmaTransfer() {
        Party payer = new Party();
        payer.setPartyIdType("MSISDN");
        payer.setPartyIdIdentifier("27713803912");
        Party payee = new Party();
        payee.setPartyIdType("ACCOUNT_ID");
        payee.setPartyIdIdentifier("S000000001");

        GsmaTransfer transfer = new GsmaTransfer();
        transfer.setPayer(List.of(payer));
        transfer.setPayee(List.of(payee));
        transfer.setAmount("100");
        transfer.setCurrency("USD");
        return transfer;
    }

    /**
     * The channelRequest string this method produces is stored as a Zeebe variable and read by other components. With
     * the configured mapper the null fields are dropped, as they are everywhere else in this connector; with a plain
     * mapper they are all written out.
     */
    @Test
    void channelRequestIsWrittenWithTheConfiguredMapper() throws Exception {
        String withConfigured = zeebeUtil(configuredMapper()).convertGsmaTransfertoTransactionChannel(gsmaTransfer(), "000000001");
        String withPlain = zeebeUtil(new ObjectMapper()).convertGsmaTransfertoTransactionChannel(gsmaTransfer(), "000000001");

        assertFalse(withConfigured.contains(":null"), "configured mapper must not write null fields, got: " + withConfigured);
        assertTrue(withPlain.contains(":null"), "a plain mapper does write them, which is the difference this test is about");
    }
}
