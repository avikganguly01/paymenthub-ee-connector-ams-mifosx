package org.mifos.connector.ams.fineract;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.File;
import java.io.IOException;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.security.cert.X509Certificate;
import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManagerFactory;
import javax.net.ssl.X509TrustManager;
import org.apache.hc.client5.http.ssl.TrustAllStrategy;
import org.apache.hc.core5.ssl.SSLContextBuilder;
import org.apache.hc.core5.ssl.SSLContexts;
import org.mifos.connector.ams.properties.AmsLocalProperties;
import org.mifos.connector.ams.properties.MockServiceProperties;
import org.mifos.connector.ams.tenant.TenantService;
import org.mifos.connector.common.webclient.RestClients;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.client.RestClient;

@Configuration
class FineractConfig {

    @Bean
    RestClient fineractHttp(AmsLocalProperties ams) throws GeneralSecurityException, IOException {
        if (!ams.serverCertCheck()) {
            // here and not in client(), so that it is said once
            LoggerFactory.getLogger(FineractConfig.class).warn(
                    "Certificates and host names of Fineract are not checked. Set ams.local.server-cert-check to true to check them.");
        }
        return client(ams);
    }

    /**
     * For the account and batch paths. It has its own connections, so that they and the job workers don't wait for each
     * other.
     */
    @Bean(defaultCandidate = false)
    FineractClient fineractForPaths(TenantService tenants, AmsLocalProperties ams, MockServiceProperties stub, ObjectMapper json)
            throws GeneralSecurityException, IOException {
        return new FineractClient(client(ams), tenants, ams, stub, json);
    }

    private static RestClient client(AmsLocalProperties ams) throws GeneralSecurityException, IOException {
        return RestClients.builder(tls(ams), ams.serverCertCheck()).build();
    }

    /** The keystore holds our own certificate, and with server-cert-check also certificates we trust besides Java's. */
    private static SSLContext tls(AmsLocalProperties ams) throws GeneralSecurityException, IOException {
        char[] password = ams.keystorePassword().toCharArray();
        KeyStore keystore = KeyStore.getInstance(new File(ams.keystorePath()), password);
        SSLContextBuilder tls = SSLContexts.custom().loadKeyMaterial(keystore, password);
        if (!ams.serverCertCheck()) {
            return tls.loadTrustMaterial(TrustAllStrategy.INSTANCE).build();
        }
        // Java asks only one trust manager, so both lists have to be in the same one
        TrustManagerFactory java = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        java.init((KeyStore) null);
        for (X509Certificate trusted : ((X509TrustManager) java.getTrustManagers()[0]).getAcceptedIssuers()) {
            keystore.setCertificateEntry("java " + trusted.getSubjectX500Principal() + trusted.getSerialNumber(), trusted);
        }
        return tls.loadTrustMaterial(keystore, null).build();
    }
}
