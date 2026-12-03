package wallet;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.sun.net.httpserver.HttpServer;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import org.junit.jupiter.api.Test;

/** End to end over real HTTP, so we know the endpoints and status codes are wired up. */
class ApiTest {

    private final HttpClient client = HttpClient.newHttpClient();

    @Test
    void fullFlowOverHttp() throws Exception {
        HttpServer server = Server.start(Wallet.inMemory(), 0);
        String base = "http://localhost:" + server.getAddress().getPort();
        try {
            assertEquals(201, post(base + "/accounts", "", null).statusCode());
            assertEquals(201, post(base + "/accounts", "", null).statusCode());

            HttpResponse<String> dep = post(base + "/accounts/1/deposits", "{\"amount\": 1000}", null);
            assertEquals(200, dep.statusCode());
            assertEquals("{\"id\":1,\"balance\":1000}", dep.body());

            String transfer = "{\"from\": 1, \"to\": 2, \"amount\": 300}";
            HttpResponse<String> ok = post(base + "/transfers", transfer, "k1");
            assertEquals(200, ok.statusCode());
            assertEquals(ok.body(), post(base + "/transfers", transfer, "k1").body()); // replayed

            HttpResponse<String> refused = post(base + "/transfers", "{\"from\": 2, \"to\": 1, \"amount\": 301}", null);
            assertEquals(422, refused.statusCode());
            assertTrue(refused.body().contains("insufficient_funds"));

            assertEquals(400, post(base + "/accounts/1/deposits", "{\"amount\": 10.5}", null).statusCode());
            assertEquals(404, get(base + "/accounts/42").statusCode());
            assertEquals(409, post(base + "/transfers", "{\"from\": 1, \"to\": 2, \"amount\": 1}", "k1").statusCode());

            assertEquals("{\"id\":1,\"balance\":700}", get(base + "/accounts/1").body());
            assertEquals("{\"id\":2,\"balance\":300}", get(base + "/accounts/2").body());
        } finally {
            server.stop(0);
        }
    }

    private HttpResponse<String> post(String url, String body, String key) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(url))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body));
        if (key != null) {
            b.header("Idempotency-Key", key);
        }
        return client.send(b.build(), HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> get(String url) throws Exception {
        return client.send(HttpRequest.newBuilder(URI.create(url)).GET().build(),
                HttpResponse.BodyHandlers.ofString());
    }
}
