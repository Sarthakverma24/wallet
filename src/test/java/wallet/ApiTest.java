package wallet;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.sun.net.httpserver.HttpServer;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import org.junit.jupiter.api.Test;

/** End to end over real HTTP, so we know the endpoints, auth and status codes are wired up. */
class ApiTest {

    private final HttpClient client = HttpClient.newHttpClient();

    @Test
    void fullFlowOverHttp() throws Exception {
        HttpServer server = Server.start(Wallet.inMemory(), 0);
        String base = "http://localhost:" + server.getAddress().getPort();
        try {
            assertEquals("{\"status\":\"ok\"}", get(base + "/health", null).body());

            HttpResponse<String> created = post(base + "/accounts", "", null, null);
            assertEquals(201, created.statusCode());
            String keyA = (String) Json.parse(created.body()).get("apiKey");
            String keyB = (String) Json.parse(post(base + "/accounts", "", null, null).body()).get("apiKey");

            // Auth: no key, or someone else's key, is refused.
            assertEquals(401, post(base + "/accounts/1/deposits", "{\"amount\": 1000}", null, null).statusCode());
            assertEquals(401, post(base + "/accounts/1/deposits", "{\"amount\": 1000}", keyB, null).statusCode());
            assertEquals(401, get(base + "/accounts/1", null).statusCode());
            assertEquals(401, get(base + "/accounts/42", keyA).statusCode());

            HttpResponse<String> dep = post(base + "/accounts/1/deposits", "{\"amount\": 1000}", keyA, null);
            assertEquals(200, dep.statusCode());
            assertEquals("{\"id\":1,\"balance\":1000}", dep.body());

            String transfer = "{\"from\": 1, \"to\": 2, \"amount\": 300}";
            assertEquals(401, post(base + "/transfers", transfer, keyB, null).statusCode()); // b can't spend a's money
            HttpResponse<String> ok = post(base + "/transfers", transfer, keyA, "k1");
            assertEquals(200, ok.statusCode());
            assertEquals(ok.body(), post(base + "/transfers", transfer, keyA, "k1").body()); // replayed

            HttpResponse<String> refused = post(base + "/transfers", "{\"from\": 2, \"to\": 1, \"amount\": 301}", keyB, null);
            assertEquals(422, refused.statusCode());
            assertTrue(refused.body().contains("insufficient_funds"));

            assertEquals(404, post(base + "/transfers", "{\"from\": 1, \"to\": 42, \"amount\": 1}", keyA, null).statusCode());
            assertEquals(400, post(base + "/accounts/1/deposits", "{\"amount\": 10.5}", keyA, null).statusCode());
            assertEquals(409, post(base + "/transfers", "{\"from\": 1, \"to\": 2, \"amount\": 1}", keyA, "k1").statusCode());
            assertEquals(413, post(base + "/accounts/1/deposits", "{\"amount\": 1" + " ".repeat(20_000) + "}", keyA, null).statusCode());

            assertEquals("{\"id\":1,\"balance\":700}", get(base + "/accounts/1", keyA).body());
            assertEquals("{\"id\":2,\"balance\":300}", get(base + "/accounts/2", keyB).body());

            HttpResponse<String> history = get(base + "/accounts/1/transactions", keyA);
            assertEquals(200, history.statusCode());
            assertTrue(history.body().startsWith("{\"id\":1,\"transactions\":[{\"seq\":4,"), history.body());
            assertTrue(history.body().contains("\"type\":\"transfer_out\",\"amount\":300,\"counterparty\":2,\"balanceAfter\":700"),
                    history.body());
        } finally {
            server.stop(0);
        }
    }

    private HttpResponse<String> post(String url, String body, String apiKey, String idemKey) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(url))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body));
        if (apiKey != null) {
            b.header("Authorization", "Bearer " + apiKey);
        }
        if (idemKey != null) {
            b.header("Idempotency-Key", idemKey);
        }
        return client.send(b.build(), HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> get(String url, String apiKey) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(url)).GET();
        if (apiKey != null) {
            b.header("Authorization", "Bearer " + apiKey);
        }
        return client.send(b.build(), HttpResponse.BodyHandlers.ofString());
    }
}
