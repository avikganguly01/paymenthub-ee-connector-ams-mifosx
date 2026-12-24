package org.mifos.connector;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import org.apache.camel.Processor;
import org.mifos.connector.ams.properties.AmsLocalProperties;
import org.mifos.connector.ams.properties.MockServiceProperties;
import org.mifos.connector.ams.properties.ZeebeProperties;
import org.springframework.beans.factory.config.BeanFactoryPostProcessor;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.core.env.Environment;
import org.springframework.web.client.RestTemplate;

@SpringBootApplication
@EnableConfigurationProperties({ AmsLocalProperties.class, MockServiceProperties.class, ZeebeProperties.class })
public class AmsConnectorApplication {

    public static void main(String[] args) {
        SpringApplication.run(AmsConnectorApplication.class, args);
    }

    /** Runs before any other bean, so that a Fineract CN set-up gets this message and not a missing setting's. */
    @Bean
    static BeanFactoryPostProcessor refuseFineractCn(Environment environment) {
        return beanFactory -> {
            String version = environment.getProperty("ams.local.version");
            if (environment.matchesProfiles("fincn") || (version != null && !"1.2".equals(version))) {
                throw new IllegalStateException(
                        "Fineract CN is no longer supported: remove the fincn profile, and leave ams.local.version at 1.2 (it is \""
                                + version + "\")");
            }
        };
    }

    @Bean
    public ObjectMapper objectMapper() {
        ObjectMapper objectMapper = new ObjectMapper();
        objectMapper.registerModule(new JavaTimeModule());
        objectMapper.configure(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS, false);
        return objectMapper.setSerializationInclusion(JsonInclude.Include.NON_NULL)
                .configure(DeserializationFeature.ACCEPT_SINGLE_VALUE_AS_ARRAY, true)
                .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);
    }

    @Bean
    public Processor pojoToString(ObjectMapper objectMapper) {
        return exchange -> exchange.getIn().setBody(objectMapper.writeValueAsString(exchange.getIn().getBody()));
    }

    @Bean
    public RestTemplate getRestTemplate() {
        return new RestTemplate();
    }
}
