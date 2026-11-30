package org.mifos.connector.ams.onus;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Clock;
import java.time.Duration;
import java.time.ZoneOffset;
import org.mifos.connector.ams.properties.AmsLocalProperties;
import org.mifos.connector.ams.properties.TenantProperties;
import org.mifos.connector.ams.tenant.TenantService;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.web.client.RestTemplateBuilder;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.client.RestTemplate;

/**
 * The on-us transfer (PHEE-488), for Fineract 1.2 only: Fineract CN has none of the endpoints it calls.
 *
 * <p>
 * It has its own {@link RestTemplate} with connect and read timeouts, so a stalled Fineract can't hold a worker thread
 * past the Zeebe job's timeout. The read timeout ({@code ams.local.onus.read-timeout}, 60s by default) stays well under
 * the default 5-minute job timeout.
 */
@Configuration
@ConditionalOnProperty(name = "ams.local.version", havingValue = "1.2")
public class OnUsTransferConfig {

    @Bean
    OnUsTransferService onUsTransferService(RestTemplateBuilder builder, TenantService tenantService, AmsLocalProperties amsLocalProperties,
            ObjectMapper objectMapper, TenantProperties tenantProperties,
            @Value("${ams.local.onus.connect-timeout:5s}") Duration connectTimeout,
            @Value("${ams.local.onus.read-timeout:60s}") Duration readTimeout,
            @Value("${ams.local.onus.conflict-backoff:200ms}") Duration conflictBackoff) {
        RestTemplate restTemplate = builder.connectTimeout(connectTimeout).readTimeout(readTimeout).build();
        // UTC unless a tenant names its zone (ams.local.tenants[].timezone): Fineract books in the tenant's zone
        return new OnUsTransferService(restTemplate, tenantService, amsLocalProperties, objectMapper, tenantProperties,
                Clock.system(ZoneOffset.UTC), conflictBackoff.toMillis());
    }

    @Bean
    OnUsTransferJob onUsTransferJob(OnUsTransferService onUsTransferService, ObjectMapper objectMapper) {
        return new OnUsTransferJob(onUsTransferService, objectMapper);
    }
}
