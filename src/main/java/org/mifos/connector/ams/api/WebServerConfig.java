package org.mifos.connector.ams.api;

import org.apache.catalina.connector.Connector;
import org.apache.tomcat.util.buf.EncodedSolidusHandling;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.web.embedded.tomcat.TomcatServletWebServerFactory;
import org.springframework.boot.web.server.WebServerFactoryCustomizer;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.method.HandlerTypePredicate;
import org.springframework.web.servlet.config.annotation.PathMatchConfigurer;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

/** One web server on two ports, {@code server.port} and {@code camel.server-port}. Every path is on both. */
@Configuration
class WebServerConfig implements WebMvcConfigurer, WebServerFactoryCustomizer<TomcatServletWebServerFactory> {

    private final int secondPort;

    WebServerConfig(@Value("${camel.server-port:5000}") int secondPort) {
        this.secondPort = secondPort;
    }

    @Override
    public void customize(TomcatServletWebServerFactory server) {
        Connector second = new Connector(TomcatServletWebServerFactory.DEFAULT_PROTOCOL);
        second.setPort(secondPort);
        server.addAdditionalTomcatConnectors(second);
        allowSlashInIdentifier(second);
        server.addConnectorCustomizers(WebServerConfig::allowSlashInIdentifier);
    }

    /** Callers send it as %2F, which Tomcat refuses by itself. */
    private static void allowSlashInIdentifier(Connector connector) {
        connector.setEncodedSolidusHandling(EncodedSolidusHandling.PASS_THROUGH.getValue());
    }

    @Override
    public void configurePathMatch(PathMatchConfigurer paths) {
        paths.addPathPrefix("/fineract", HandlerTypePredicate.forBasePackage("org.mifos.connector.fineractstub"));
    }
}
