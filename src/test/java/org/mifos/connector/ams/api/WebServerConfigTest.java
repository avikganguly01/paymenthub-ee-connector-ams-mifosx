package org.mifos.connector.ams.api;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.web.embedded.tomcat.TomcatWebServer;
import org.springframework.boot.web.servlet.context.ServletWebServerApplicationContext;
import org.springframework.context.ApplicationContextInitializer;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.core.env.SystemEnvironmentPropertySource;
import org.springframework.test.context.ContextConfiguration;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.DEFINED_PORT)
@ContextConfiguration(initializers = WebServerConfigTest.EnvironmentVariables.class)
class WebServerConfigTest {

    static class EnvironmentVariables implements ApplicationContextInitializer<ConfigurableApplicationContext> {

        @Override
        public void initialize(ConfigurableApplicationContext context) {
            // port 0: any free one
            context.getEnvironment().getPropertySources()
                    .addFirst(new SystemEnvironmentPropertySource("test-systemEnvironment",
                            Map.of("SERVER_PORT", "0", "CAMEL_SERVER_PORT", "0", "ZEEBE_ENABLED", "false", "AMS_LOCAL_KEYSTOREPATH",
                                    System.getProperty("java.home") + "/lib/security/cacerts")));
        }
    }

    @Autowired
    private ServletWebServerApplicationContext application;

    private int port(int connector) {
        return ((TomcatWebServer) application.getWebServer()).getTomcat().getService().findConnectors()[connector].getLocalPort();
    }

    private static int status(String method, int port, String path) throws Exception {
        HttpRequest request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
                .header("Content-Type", "application/json").method(method, HttpRequest.BodyPublishers.ofString("{}")).build();
        return HttpClient.newHttpClient().send(request, HttpResponse.BodyHandlers.discarding()).statusCode();
    }

    @Test
    void bothPortSettingsStillWork() throws Exception {
        assertThat(port(0)).isNotEqualTo(7070);
        assertThat(status("GET", port(0), "/fineract/savingsaccount")).isEqualTo(200);
        assertThat(port(1)).isNotEqualTo(5000);
        assertThat(status("GET", port(1), "/ams/accounts/MSISDN/1/statemententries")).isEqualTo(204);
    }

    @Test
    void anIdentifierMayHaveASlash() throws Exception {
        for (int connector : new int[] { 0, 1 }) {
            assertThat(status("GET", port(connector), "/ams/accounts/ALIAS/a%2Fb/statemententries")).isEqualTo(204);
        }
    }

    @Test
    void healthStaysWhereItWas() throws Exception {
        assertThat(status("GET", port(0), "/fineract/actuator/health")).isEqualTo(200);
    }

    @Test
    void theStubKeepsItsPrefix() throws Exception {
        assertThat(status("POST", port(0), "/fineract/savingsaccount/transfers")).isEqualTo(200);
        assertThat(status("POST", port(0), "/fineract/transactions/loanrepayment")).isEqualTo(200);
        assertThat(status("POST", port(0), "/fineract/transactions/deposit")).isEqualTo(400);
        assertThat(status("GET", port(0), "/savingsaccount")).isEqualTo(404);
    }
}
