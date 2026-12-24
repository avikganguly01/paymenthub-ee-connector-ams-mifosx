package org.mifos.connector.ams.tenant;

import static java.nio.charset.StandardCharsets.UTF_8;

import java.util.Base64;
import java.util.Map;
import org.mifos.connector.ams.properties.Tenant;
import org.mifos.connector.ams.properties.TenantProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpHeaders;
import org.springframework.stereotype.Component;

@Component
public class TenantService {

    public static final String FINERACT_PLATFORM_TENANT_ID_HEADER = "Fineract-Platform-TenantId";

    private Logger logger = LoggerFactory.getLogger(this.getClass());

    private final TenantProperties tenantProperties;

    public TenantService(TenantProperties tenantProperties) {
        this.tenantProperties = tenantProperties;
    }

    public Map<String, Object> getHeaders(String tenantName) {
        logger.info("Getting headers for tenant: {}", tenantName);
        Tenant tenant = tenantProperties.getTenant(tenantName);
        if (!"basic".equals(tenant.getAuthtype())) {
            throw new RuntimeException("Unsupported authType: " + tenant.getAuthtype() + ", for tenant: " + tenantName);
        }
        String login = tenant.getUser() + ":" + tenant.getPassword();
        return Map.of(FINERACT_PLATFORM_TENANT_ID_HEADER, tenantName, HttpHeaders.AUTHORIZATION,
                "Basic " + Base64.getEncoder().encodeToString(login.getBytes(UTF_8)));
    }
}
