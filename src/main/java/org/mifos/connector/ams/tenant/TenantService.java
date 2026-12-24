package org.mifos.connector.ams.tenant;

import static java.nio.charset.StandardCharsets.UTF_8;

import jakarta.ws.rs.core.HttpHeaders;
import java.util.Base64;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.mifos.connector.ams.properties.AmsLocalProperties;
import org.mifos.connector.ams.properties.Tenant;
import org.mifos.connector.ams.properties.TenantProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

@Component
// @ConditionalOnExpression("${ams.local.enabled}")
public class TenantService {

    public static final String FINERACT_PLATFORM_TENANT_ID_HEADER = "Fineract-Platform-TenantId";

    private Logger logger = LoggerFactory.getLogger(this.getClass());

    private final TenantProperties tenantProperties;

    private final String amsLocalVersion;

    private final Map<String, CachedTenantAuth> cachedTenantAuths = new ConcurrentHashMap<>();

    public TenantService(TenantProperties tenantProperties, AmsLocalProperties amsLocalProperties) {
        this.tenantProperties = tenantProperties;
        this.amsLocalVersion = amsLocalProperties.version();
    }

    public Map<String, Object> getHeaders(String tenantName) {
        logger.info("Getting headers for tenant: {}", tenantName);
        Tenant tenant = tenantProperties.getTenant(tenantName);
        Map<String, Object> headers = new HashMap<>();

        if ("1.2".equals(amsLocalVersion)) {
            headers.put(FINERACT_PLATFORM_TENANT_ID_HEADER, tenantName);
        } else {
            throw new RuntimeException("Unsupported Fineract version: " + amsLocalVersion);
        }

        headers.put(HttpHeaders.AUTHORIZATION, getTenantAuthData(tenant).getToken());

        return headers;
    }

    private CachedTenantAuth getTenantAuthData(Tenant tenant) {
        CachedTenantAuth cachedTenantAuth = cachedTenantAuths.get(tenant.getName());
        if (cachedTenantAuth == null) {
            cachedTenantAuth = login(tenant);
            cachedTenantAuths.put(tenant.getName(), cachedTenantAuth);
        }
        return cachedTenantAuth;
    }

    private CachedTenantAuth login(Tenant tenant) {
        String tenantAuthtype = tenant.getAuthtype();
        if ("1.2".equals(amsLocalVersion) && "basic".equals(tenantAuthtype)) {
            return new CachedTenantAuth(
                    "Basic " + Base64.getEncoder().encodeToString((tenant.getUser() + ":" + tenant.getPassword()).getBytes(UTF_8)));
        } else if ("1.2".equals(amsLocalVersion) && "oauth".equals(tenantAuthtype)) {
            // TODO implement
            throw new RuntimeException("Unsupported authType: " + tenantAuthtype + ", for local fsp version: " + amsLocalVersion
                    + ", for tenant: " + tenant.getName());
        } else {
            throw new RuntimeException("Unsupported authType: " + tenantAuthtype + ", for local fsp version: " + amsLocalVersion
                    + ", for tenant: " + tenant.getName());
        }
    }
}
