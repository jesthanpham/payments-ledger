package dev.ledger;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.UUID;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** A tiny HTTP client for the tests. Thread-safe, so concurrency tests can share one. */
class Api {

    record Res(int status, String raw, JsonNode json, boolean replayed) {
        String code() {
            return json.path("code").asString();
        }

        UUID id() {
            return UUID.fromString(json.path("id").asString());
        }
    }

    private static final JsonMapper JSON = JsonMapper.builder().build();

    private final HttpClient client = HttpClient.newHttpClient();
    private final String base;

    Api(int port) {
        this.base = "http://localhost:" + port;
    }

    Res post(String path, String key, String body) {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create(base + path))
                .timeout(Duration.ofSeconds(30))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body));
        if (key != null) {
            request.header("Idempotency-Key", key);
        }
        return send(request.build());
    }

    /** Uploads a CSV file body, as the bank file endpoint expects. */
    Res postCsv(String path, byte[] body) {
        return send(HttpRequest.newBuilder(URI.create(base + path))
                .timeout(Duration.ofSeconds(60))
                .header("Content-Type", "text/csv")
                .POST(HttpRequest.BodyPublishers.ofByteArray(body))
                .build());
    }

    Res get(String path) {
        return send(HttpRequest.newBuilder(URI.create(base + path)).timeout(Duration.ofSeconds(30)).GET().build());
    }

    private Res send(HttpRequest request) {
        try {
            HttpResponse<String> response = client.send(request, HttpResponse.BodyHandlers.ofString());
            String raw = response.body();
            JsonNode json = raw.isBlank() ? JSON.createObjectNode() : JSON.readTree(raw);
            boolean replayed = response.headers().firstValue("Idempotent-Replayed").isPresent();
            return new Res(response.statusCode(), raw, json, replayed);
        } catch (IOException e) {
            throw new IllegalStateException(e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    // ---- shortcuts that build the JSON bodies ----

    UUID newAccount(String currency) {
        Res r = post("/accounts", null, "{\"name\":\"test\",\"currency\":\"" + currency + "\"}");
        if (r.status() != 201) {
            throw new IllegalStateException("could not create account: " + r.raw());
        }
        return r.id();
    }

    /** A CAD account already holding the given amount. */
    UUID fundedAccount(long cents) {
        UUID id = newAccount("CAD");
        deposit(id, cents, "CAD");
        return id;
    }

    Res deposit(UUID account, long cents, String currency) {
        return post("/deposits", key(), amountBody(account, cents, currency));
    }

    Res transfer(String key, UUID from, UUID to, long cents) {
        return post("/transfers", key, twoBody(from, to, cents, "CAD"));
    }

    Res transfer(UUID from, UUID to, long cents) {
        return transfer(key(), from, to, cents);
    }

    Res hold(UUID from, UUID to, long cents) {
        return post("/holds", key(), twoBody(from, to, cents, "CAD"));
    }

    static String amountBody(UUID account, long cents, String currency) {
        return "{\"accountId\":\"" + account + "\",\"amountMinor\":" + cents + ",\"currency\":\"" + currency + "\"}";
    }

    static String twoBody(UUID from, UUID to, long cents, String currency) {
        return "{\"fromAccountId\":\"" + from + "\",\"toAccountId\":\"" + to + "\",\"amountMinor\":" + cents
                + ",\"currency\":\"" + currency + "\"}";
    }

    static String key() {
        return UUID.randomUUID().toString();
    }

    long balance(UUID account) {
        return get("/accounts/" + account).json().path("balanceMinor").asLong();
    }

    long held(UUID account) {
        return get("/accounts/" + account).json().path("heldMinor").asLong();
    }

    long available(UUID account) {
        return get("/accounts/" + account).json().path("availableMinor").asLong();
    }
}
