package org.mifos.connector.ams.recording;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.anyUrl;
import static com.github.tomakehurst.wiremock.client.WireMock.equalTo;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.request;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathMatching;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.options;
import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.client.ResponseDefinitionBuilder;
import com.github.tomakehurst.wiremock.http.Fault;
import com.github.tomakehurst.wiremock.stubbing.Scenario;
import com.github.tomakehurst.wiremock.stubbing.ServeEvent;
import com.github.tomakehurst.wiremock.verification.LoggedRequest;
import io.camunda.zeebe.client.ZeebeClient;
import java.io.IOException;
import java.net.ServerSocket;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.Supplier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.mifos.connector.common.worker.WorkerHarness;
import org.mifos.connector.common.worker.WorkerHarness.Outcome;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * The set-up of the recordings: the connector as shipped, WorkerHarness as Zeebe and WireMock as Fineract. The
 * recordings were made from the Camel code and must not depend on Camel to compile.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles({ "fin12", "bb" })
@Import(FineractRecording.Zeebe.class)
abstract class FineractRecording {

    static final String PHONE = "+27710101999";
    static final Outcome TOLD_NOTHING = new Outcome(null, null, null, null);

    /** The body of a 500 that Fineract answers itself, and of a 502 from a proxy in front of it. */
    static final String SERVER_ERROR = "{\"status\":500,\"error\":\"Internal Server Error\"}";
    static final String GATEWAY_ERROR = "<html>Bad Gateway</html>";

    static final String PARTIES = "/interoperation/parties/.*";
    static final String NO_ANSWER = "No answer: NoHttpResponseException";

    private static final String API = "/fineract-provider/api/v1";
    /** mifos:password, from application-bb.yml. */
    static final String LOGIN = "Basic bWlmb3M6cGFzc3dvcmQ=";
    private static final ObjectMapper JSON = new ObjectMapper().enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS);

    // Without http2PlainDisabled, WireMock loses the body of a request that offers to switch to HTTP/2, as CXF's do.
    static final WireMockServer FINERACT = new WireMockServer(options().port(freePort()).http2PlainDisabled(true));

    static {
        FINERACT.start();
    }

    @TestConfiguration
    static class Zeebe {

        @Bean
        WorkerHarness harness() {
            return new WorkerHarness();
        }

        @Bean
        @Primary
        ZeebeClient harnessClient(WorkerHarness harness) {
            return harness.client();
        }
    }

    @Autowired
    WorkerHarness zeebe;

    /** Where the connector's own paths are. */
    @Value("http://localhost:${camel.server-port}")
    String connector;

    @DynamicPropertySource
    static void hostsPortAndKeyStore(DynamicPropertyRegistry registry) {
        int port = freePort();
        registry.add("camel.server-port", () -> port);
        // each setting its own prefix, so that a request to the wrong host shows
        for (String api : List.of("interop", "customer", "account", "loan")) {
            registry.add("ams.local." + api + ".host", () -> FINERACT.baseUrl() + "/" + api);
        }
        registry.add("ams.local.keystore-path", () -> System.getProperty("java.home") + "/lib/security/cacerts");
    }

    /**
     * A port that is free on all addresses. Spring's TestSocketUtils looks only at localhost, and may return a port
     * that an outgoing connection takes before the connector starts.
     */
    private static int freePort() {
        while (true) {
            int port = ThreadLocalRandom.current().nextInt(10_000, 30_000);
            try (ServerSocket socket = new ServerSocket(port)) {
                return socket.getLocalPort();
            } catch (IOException taken) {
                // try another one
            }
        }
    }

    @BeforeEach
    void forgetEarlierTests() {
        FINERACT.resetAll();
        zeebe.clear();
    }

    @AfterEach
    void noStepSendsAMessageOrStartsAWorkflow() {
        assertThat(zeebe.messages()).isEmpty();
        assertThat(zeebe.started()).isEmpty();
    }

    /** Fineract's answer to the party lookup, which nearly every step calls first. */
    static void answer(String externalAccountId) {
        answer("GET", PARTIES, 200, "{\"accountId\":\"" + externalAccountId + "\"}");
    }

    /** Answers this path under each of the host settings. */
    static void answer(String method, String path, int status, String body) {
        FINERACT.stubFor(request(method, urlPathMatching("/\\w+" + API + path))
                .willReturn(aResponse().withStatus(status).withHeader("Content-Type", "application/json").withBody(body)));
    }

    /** The first {@code times} requests meet a conflict; after them, the answer given before counts. */
    static void answerConflictFirst(int times, String path) {
        for (int i = 0; i < times; i++) {
            FINERACT.stubFor(request("POST", urlPathMatching("/\\w+" + API + path)).inScenario("conflict")
                    .whenScenarioStateIs(i == 0 ? Scenario.STARTED : "conflict " + i).willSetStateTo("conflict " + (i + 1))
                    .willReturn(aResponse().withStatus(409).withBody(refusal("error.msg.platform.service.query.conflict"))));
        }
    }

    /** The answer to a payment with this Idempotency-Key; under any other key the answer given before counts. */
    static void answerKey(String key, ResponseDefinitionBuilder answer) {
        FINERACT.stubFor(post(anyUrl()).withHeader("Idempotency-Key", equalTo(key)).willReturn(answer));
    }

    static String callbackUrl() {
        return FINERACT.baseUrl() + "/callback";
    }

    static void answerCallback(int status) {
        FINERACT.stubFor(post(urlPathEqualTo("/callback")).willReturn(aResponse().withStatus(status)));
    }

    /** Fineract takes the request, and the connection ends without an answer. */
    static void loseAnswer(String method, String path) {
        FINERACT.stubFor(request(method, urlPathMatching("/\\w+" + API + path)).willReturn(aResponse().withFault(Fault.EMPTY_RESPONSE)));
    }

    static String refusal(String code) {
        return """
                {"developerMessage":"The request was refused.","httpStatusCode":"403","defaultUserMessage":"Refused.",
                "userMessageGlobalisationCode":"validation.msg.domain.rule.violation","errors":[{"developerMessage":"Not possible: 7",
                "defaultUserMessage":"Not possible.","userMessageGlobalisationCode":"%s","parameterName":"id","value":"7",
                "args":[{"value":7}]}]}""".formatted(code);
    }

    static String refusalWithoutDetails(String code) {
        return """
                {"developerMessage":"The request was refused.","httpStatusCode":"403","defaultUserMessage":"Refused.",
                "userMessageGlobalisationCode":"%s","errors":[]}""".formatted(code);
    }

    /** The variables after a refusal by Fineract. */
    static Map<String, Object> refused(String refusal, String errorCode, String errorInformation) {
        return Map.of("errorCode", errorCode, "errorInformation", errorInformation, "errorPayload", parsed(refusal), "isErrorHandled", true,
                "fineractResponseBody", parsed(refusal));
    }

    /** {@code errorInformation} for a refusal that Payment Hub has its own code for. */
    static String hubError(String code, String description, String developerMessage, String userMessage) {
        return text(Map.of("errorCategory", "Interop", "errorCode", code, "errorDescription", description, "developerMessage",
                developerMessage, "defaultUserMessage", userMessage));
    }

    /** The variables when the job names a bank this connector doesn't serve. */
    static Map<String, Object> unknownBank() {
        String text = "Payee FSP not configured";
        return Map.of("errorCode", "PayeeFspNotConfigured", "errorInformation", hubError("PayeeFspNotConfigured", text, text, text),
                "errorPayload", text, "isErrorHandled", true, "fineractResponseBody", text);
    }

    /** The variables after a failure that Fineract gave no code for. */
    static Map<String, Object> noCode() {
        Map<String, Object> variables = new HashMap<>(Map.of("isErrorHandled", true));
        List.of("errorCode", "errorInformation", "errorPayload").forEach(name -> variables.put(name, null));
        return variables;
    }

    Outcome runWhileFineractIsDown(String jobType, Map<String, Object> job) {
        return whileFineractIsDown(() -> zeebe.run(jobType, job));
    }

    static <T> T whileFineractIsDown(Supplier<T> action) {
        FINERACT.stop();
        try {
            return action.get();
        } finally {
            FINERACT.start();
        }
    }

    /** Runs a job that can't be done as it is: no try is left, and Fineract isn't asked. */
    void stopsForAPerson(String jobType, Map<String, Object> job, String message) {
        Outcome outcome = zeebe.run(jobType, job);
        assertThat(outcome.retriesLeft()).isZero();
        assertThat(outcome.message()).isEqualTo(message);
        assertThat(received()).isEmpty();
    }

    /** Runs a job whose outcome is unclear: Zeebe has to run it again, and the payment isn't reported as failed. */
    void isTriedAgain(String jobType, Map<String, Object> job, String message) {
        assertThat(zeebe.run(jobType, job)).isEqualTo(new Outcome(null, 2, Duration.ofSeconds(10), message));
    }

    /** Runs a job that has to complete, and compares the workflow's variables afterwards. */
    void completes(String jobType, Map<String, Object> job, Map<String, Object> added) {
        assertVariables(job, completed(jobType, job), added);
    }

    /**
     * The workflow has the job's variables with the completion's on top, so a step may leave out what it didn't change.
     */
    static void assertVariables(Map<String, Object> job, Map<String, Object> completed, Map<String, Object> added) {
        assertThat(json(after(job, completed))).isEqualTo(json(after(job, added)));
    }

    Map<String, Object> completed(String jobType, Map<String, Object> job) {
        Outcome outcome = zeebe.run(jobType, job);
        assertThat(outcome.completed()).as("completed; Zeebe was told %s", outcome).isNotNull();
        return outcome.completed();
    }

    private static Map<String, Object> after(Map<String, Object> job, Map<String, Object> completion) {
        Map<String, Object> variables = new HashMap<>(job);
        variables.putAll(completion);
        return variables;
    }

    /**
     * What Fineract received, oldest first: tenant, method, path and body. {@code loan:/x} stands for
     * {@code /fineract-provider/api/v1/x} at {@code ams.local.loan.host}. Bodies are in the form of {@link #json}.
     */
    static List<String> received() {
        return requests().stream().map(FineractRecording::describe).toList();
    }

    static List<LoggedRequest> requests() {
        return FINERACT.getAllServeEvents().reversed().stream().map(ServeEvent::getRequest).toList();
    }

    private static String describe(LoggedRequest request) {
        String tenant = request.getHeader("Fineract-Platform-TenantId");
        String login = request.getHeader("Authorization");
        String sender = tenant == null && login == null ? "" : LOGIN.equals(login) ? tenant + " " : "wrong login ";
        return sender + request.getMethod() + " " + request.getUrl().replaceFirst("^/(\\w+)" + API, "$1:")
                + (request.getBody().length == 0 ? "" : " " + request.getHeader("Content-Type") + " " + json(request.getBodyAsString()));
    }

    /**
     * JSON with sorted keys, also in texts that are JSON themselves. Numbers keep their digits: 100.10 is not 100.1.
     */
    static String json(Object value) {
        try {
            return JSON.writerWithDefaultPrettyPrinter().writeValueAsString(sorted(value instanceof String text ? parsed(text) : value));
        } catch (JsonProcessingException e) {
            throw new IllegalArgumentException(e);
        }
    }

    static String text(Object json) {
        try {
            return JSON.writeValueAsString(json);
        } catch (JsonProcessingException e) {
            throw new IllegalArgumentException(e);
        }
    }

    static Object parsed(String json) {
        try {
            return JSON.readValue(json, Object.class);
        } catch (JsonProcessingException e) {
            throw new IllegalArgumentException("Not JSON: " + json, e);
        }
    }

    private static Object sorted(Object value) {
        if (value instanceof Map<?, ?> map) {
            Map<Object, Object> sorted = new TreeMap<>();
            map.forEach((name, entry) -> sorted.put(name, sorted(entry)));
            return sorted;
        }
        if (value instanceof List<?> list) {
            return list.stream().map(FineractRecording::sorted).toList();
        }
        if (value instanceof String text && text.startsWith("{\"")) {
            return Map.of("JSON text", sorted(parsed(text)));
        }
        return value;
    }
}
