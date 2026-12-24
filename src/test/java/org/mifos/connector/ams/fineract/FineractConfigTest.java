package org.mifos.connector.ams.fineract;

import static com.github.tomakehurst.wiremock.client.WireMock.anyUrl;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.ok;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.options;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.github.tomakehurst.wiremock.WireMockServer;
import java.nio.file.Path;
import javax.net.ssl.SSLException;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.mifos.connector.ams.properties.AmsLocalProperties;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

/** Fineract asks for our certificate here. Both certificates are made out to localhost. */
@ExtendWith(OutputCaptureExtension.class)
class FineractConfigTest {

    @TempDir
    private static Path folder;

    @BeforeAll
    static void makeCertificates() throws Exception {
        for (String owner : new String[] { "ours", "other" }) {
            new ProcessBuilder(System.getProperty("java.home") + "/bin/keytool", "-genkeypair", "-keyalg", "RSA", "-dname",
                    "CN=" + owner + ".test", "-ext", "SAN=dns:localhost", "-storepass", "changeit", "-keystore", keystore(owner)).start()
                    .waitFor();
        }
    }

    private static String keystore(String owner) {
        return folder.resolve(owner + ".p12").toString();
    }

    private static AmsLocalProperties ams(boolean serverCertCheck) {
        return new AmsLocalProperties("1.2", true, keystore("ours"), "changeit", serverCertCheck, null, null, null, null);
    }

    private static String call(String fineractsKeystore, boolean serverCertCheck) throws Exception {
        return call(fineractsKeystore, serverCertCheck, "localhost");
    }

    private static String call(String fineractsKeystore, boolean serverCertCheck, String host) throws Exception {
        WireMockServer fineract = new WireMockServer(options().dynamicPort().dynamicHttpsPort().keystorePath(keystore(fineractsKeystore))
                .keystorePassword("changeit").keyManagerPassword("changeit").needClientAuth(true).trustStorePath(keystore("ours"))
                .trustStorePassword("changeit"));
        fineract.stubFor(get(anyUrl()).willReturn(ok("hello")));
        fineract.start();
        try {
            return new FineractConfig().fineractHttp(ams(serverCertCheck)).get().uri("https://" + host + ":" + fineract.httpsPort())
                    .retrieve().body(String.class);
        } finally {
            fineract.stop();
        }
    }

    @Test
    void aCertificateFromTheKeystoreIsTrusted() throws Exception {
        assertThat(call("ours", true)).isEqualTo("hello");
    }

    @Test
    void anyOtherIsTrustedOnlyWithoutTheCheck() throws Exception {
        assertThat(call("other", false)).isEqualTo("hello");
        assertThatThrownBy(() -> call("other", true)).hasCauseInstanceOf(SSLException.class);
    }

    @Test
    void aKnownCertificateForAnotherHostNameIsTrustedOnlyWithoutTheCheck() throws Exception {
        assertThat(call("ours", false, "127.0.0.1")).isEqualTo("hello");
        assertThatThrownBy(() -> call("ours", true, "127.0.0.1")).hasCauseInstanceOf(SSLException.class);
    }

    @Test
    void aMissingCheckIsWarnedAboutOnce(CapturedOutput log) throws Exception {
        new FineractConfig().fineractHttp(ams(true));
        assertThat(log).doesNotContain("server-cert-check");
        new FineractConfig().fineractHttp(ams(false));
        new FineractConfig().fineractForPaths(null, ams(false), null, null);
        assertThat(log.getAll().lines().filter(line -> line.contains("server-cert-check"))).singleElement().asString().contains("WARN")
                .doesNotContain("changeit", "ours.p12");
    }

    @Test
    void aCertificateFromJavasListIsTrusted() throws Exception {
        System.setProperty("javax.net.ssl.trustStore", keystore("other"));
        System.setProperty("javax.net.ssl.trustStorePassword", "changeit");
        try {
            assertThat(call("other", true)).isEqualTo("hello");
        } finally {
            System.clearProperty("javax.net.ssl.trustStore");
            System.clearProperty("javax.net.ssl.trustStorePassword");
        }
    }
}
