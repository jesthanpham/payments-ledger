package dev.ledger;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** Wrong method (405) and wrong content type (415) on real routes: problem documents with a code. */
class ErrorResponseTest extends IntegrationTest {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private final HttpClient client = HttpClient.newHttpClient();

    private record Reply(int status, String contentType, JsonNode json, String raw) {
    }

    @Test
    void aWrongMethodOnAnExistingPathIs405WithAProblemDocument() {
        UUID id = UUID.randomUUID();
        String[][] cases = {
                // method, path
                {"GET", "/deposits"},
                {"GET", "/withdrawals"},
                {"GET", "/transfers"},
                {"PUT", "/transfers"},
                {"DELETE", "/transfers/" + id},
                {"POST", "/transfers/" + id},
                {"GET", "/transfers/" + id + "/reversal"},
                {"GET", "/holds"},
                {"GET", "/holds/" + id + "/capture"},
                {"PUT", "/holds/" + id + "/release"},
                {"DELETE", "/accounts/" + id},
                {"PUT", "/accounts"},
                {"GET", "/accounts"},
                {"POST", "/accounts/" + id + "/entries"},
                {"POST", "/integrity"},
                {"DELETE", "/integrity"},
                {"GET", "/reconciliations"},
                {"DELETE", "/reconciliations/" + id},
                {"PUT", "/reconciliations/" + id},
        };
        for (String[] c : cases) {
            Reply r = send(c[0], c[1], null, null);
            String what = c[0] + " " + c[1];
            assertThat(r.status()).as(what).isEqualTo(405);
            assertThat(r.contentType()).as(what).startsWith("application/problem+json");
            assertThat(r.json().path("code").asString()).as(what).isEqualTo("METHOD_NOT_ALLOWED");
            assertThat(r.json().path("status").asInt()).as(what).isEqualTo(405);
        }
    }

    @Test
    void aWrongMethodMovesNoMoney() {
        UUID alice = api.fundedAccount(1_000);
        Reply r = send("PUT", "/accounts/" + alice, "application/json", "{\"name\":\"x\",\"currency\":\"CAD\"}");
        assertThat(r.status()).isEqualTo(405);
        assertThat(api.balance(alice)).isEqualTo(1_000);
    }

    @Test
    void aBodyThatIsNotTheExpectedContentTypeIs415WithACode() {
        UUID alice = api.newAccount("CAD");
        Reply json = send("POST", "/deposits", "text/plain", Api.amountBody(alice, 5, "CAD"));
        assertThat(json.status()).isEqualTo(415);
        assertThat(json.json().path("code").asString()).isEqualTo("UNSUPPORTED_MEDIA_TYPE");
        assertThat(json.contentType()).startsWith("application/problem+json");

        Reply csv = send("POST", "/reconciliations?date=2019-01-02", "application/json", "{}");
        assertThat(csv.status()).isEqualTo(415);
        assertThat(csv.json().path("code").asString()).isEqualTo("UNSUPPORTED_MEDIA_TYPE");

        assertThat(api.balance(alice)).isZero();
    }

    private Reply send(String method, String path, String contentType, String body) {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + path));
        if (contentType != null) {
            request.header("Content-Type", contentType);
        }
        request.header("Idempotency-Key", Api.key());
        request.method(method, body == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(body));
        try {
            HttpResponse<String> response = client.send(request.build(), HttpResponse.BodyHandlers.ofString());
            String raw = response.body();
            return new Reply(response.statusCode(), response.headers().firstValue("Content-Type").orElse(""),
                    raw.isBlank() ? JSON.createObjectNode() : JSON.readTree(raw), raw);
        } catch (IOException e) {
            throw new IllegalStateException(e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }
}
