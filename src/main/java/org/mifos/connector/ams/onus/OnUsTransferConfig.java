package org.mifos.connector.ams.onus;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Clock;
import java.time.Duration;
import java.time.ZoneOffset;
import org.apache.hc.core5.ssl.SSLContexts;
import org.mifos.connector.ams.fineract.FineractClient;
import org.mifos.connector.ams.properties.AmsLocalProperties;
import org.mifos.connector.ams.properties.MockServiceProperties;
import org.mifos.connector.ams.properties.TenantProperties;
import org.mifos.connector.ams.tenant.TenantService;
import org.mifos.connector.common.webclient.RestClients;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.client.RestClient;

/**
 * The on-us transfer (PHEE-486), for Fineract 1.2 only: Fineract CN has none of the endpoints it calls.
 *
 * <p>
 * It has its own {@link FineractClient}, for three reasons: it has time limits of its own, it checks certificates
 * against Java's list, and all its calls go to {@code ams.local.account.host}, also with
 * {@code ams.local.enabled=false}. The read timeout ({@code ams.local.onus.read-timeout}, 60s by default) stays well
 * under the default 5-minute job timeout, so a stalled Fineract can't hold a worker thread past it.
 */
@Configuration
@ConditionalOnProperty(name = "ams.local.version", havingValue = "1.2")
public class OnUsTransferConfig {

    @Bean
    OnUsTransferService onUsTransferService(TenantService tenantService, AmsLocalProperties amsLocalProperties,
            MockServiceProperties mockServiceProperties, ObjectMapper objectMapper, TenantProperties tenantProperties,
            @Value("${ams.local.onus.connect-timeout:5s}") Duration connectTimeout,
            @Value("${ams.local.onus.read-timeout:60s}") Duration readTimeout,
            @Value("${ams.local.onus.conflict-backoff:200ms}") Duration conflictBackoff) {
        RestClient http = RestClients.builder(SSLContexts.createDefault(), true, connectTimeout, readTimeout).build();
        FineractClient fineract = new FineractClient(http, tenantService, addresses(amsLocalProperties), mockServiceProperties,
                objectMapper);
        // UTC unless a tenant names its zone (ams.local.tenants[].timezone): Fineract books in the tenant's zone
        return new OnUsTransferService(fineract, amsLocalProperties, tenantProperties, Clock.system(ZoneOffset.UTC),
                conflictBackoff.toMillis());
    }

    /** The settings with every address an on-us transfer uses at {@code ams.local.account.host}. */
    static AmsLocalProperties addresses(AmsLocalProperties ams) {
        String host = ams.account().host();
        String api = ams.account().baseUrl();
        return new AmsLocalProperties(ams.version(), true, ams.keystorePath(), ams.keystorePassword(), ams.serverCertCheck(),
                new AmsLocalProperties.Interop(host, null, api + "/interoperation/parties/{idType}/{idValue}", null, null),
                new AmsLocalProperties.Customer(host, api + "/clients/{clientId}", null),
                new AmsLocalProperties.Account(api + "/savingsaccounts", host, api), null);
    }

    @Bean
    OnUsTransferJob onUsTransferJob(OnUsTransferService onUsTransferService, ObjectMapper objectMapper) {
        return new OnUsTransferJob(onUsTransferService, objectMapper);
    }
}
