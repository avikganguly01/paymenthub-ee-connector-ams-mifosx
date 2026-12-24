package org.mifos.connector.ams.recording;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mifos.connector.ams.recording.AccountPathsTest.Path;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

@ExtendWith(OutputCaptureExtension.class)
class AnswersTest extends FineractRecording {

    private static final String READS = "/interoperation/accounts/.*";

    private HttpResponse<String> send(String method, String path, String body) {
        HttpRequest request = HttpRequest.newBuilder(URI.create(connector + path)).header("Platform-TenantId", "greenbank")
                .header("Authorization", "Bearer made-up").header("Content-Type", "application/json")
                .method(method, HttpRequest.BodyPublishers.ofString(body)).build();
        try {
            return HttpClient.newHttpClient().send(request, HttpResponse.BodyHandlers.ofString());
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private void assertOwnHeaders(Path path, int status) {
        HttpResponse<String> answer = send("GET", "/ams/accounts/MSISDN/1/" + path, "");

        assertThat(answer.statusCode()).isEqualTo(status);
        assertThat(answer.headers().map().keySet()).isSubsetOf("connection", "content-length", "content-type", "date", "keep-alive",
                "transfer-encoding");
    }

    @ParameterizedTest
    @EnumSource
    void noAnswerCarriesALogin(Path path) {
        answer("acc-1");
        answer("GET", READS, 200,
                "{\"clientId\":7,\"accountBalance\":1,\"availableBalance\":1,\"status\":\"ACTIVE\",\"subStatus\":\"NONE\"}");
        answer("GET", "/clients/.*", 200, "{}");
        assertOwnHeaders(path, 200);

        answer("GET", READS, 403, SERVER_ERROR);
        assertOwnHeaders(path, 403);
        loseAnswer("GET", READS);
        assertOwnHeaders(path, 500);

        for (int status : new int[] { 404, 500 }) {
            answer("GET", PARTIES, status, SERVER_ERROR);
            assertOwnHeaders(path, status);
        }
        answer("GET", PARTIES, 502, GATEWAY_ERROR);
        assertOwnHeaders(path, 502);
        answer("GET", PARTIES, 200, GATEWAY_ERROR);
        assertOwnHeaders(path, path == Path.status ? 503 : 400);
        loseAnswer("GET", PARTIES);
        assertOwnHeaders(path, path == Path.status ? 503 : 400);
    }

    @ParameterizedTest
    @ValueSource(strings = { "/fineract/savingsaccount/transfers", "/batches/b-1?command=authorize" })
    void aBodyThatCannotBeReadIsNotLogged(String path, CapturedOutput log) {
        assertThat(send("POST", path, "{\"payer\":{\"name\":Zanzibar").statusCode()).isEqualTo(400);

        assertThat(log).doesNotContain("Zanzibar");
    }
}
