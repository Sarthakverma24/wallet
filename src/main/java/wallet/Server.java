package wallet;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;

/**
 * HTTP layer over {@link Wallet}, using the JDK's built-in server.
 *
 *   GET  /health                               -> 200 {"status":"ok"}
 *   POST /accounts                             -> 201 {"id","balance","apiKey"}   (key shown once)
 *   GET  /accounts/{id}                        -> 200 {"id","balance"}           [auth: id]
 *   GET  /accounts/{id}/transactions           -> 200 {"id","transactions":[..]} [auth: id]
 *   POST /accounts/{id}/deposits {amount}      -> 200 {"id","balance"}           [auth: id]
 *   POST /transfers {from,to,amount}           -> 200 {"from","to",...}          [auth: from]
 *
 * Auth is "Authorization: Bearer <apiKey>". Deposits and transfers accept an
 * optional Idempotency-Key header.
 */
public final class Server {

    static final int MAX_BODY_BYTES = 16 * 1024;

    private record Response(int status, String body) {}

    private static final class BodyTooLarge extends RuntimeException {
        private static final long serialVersionUID = 1L;
    }

    private Server() {}

    public static void main(String[] args) throws IOException {
        int port = Integer.parseInt(System.getenv().getOrDefault("PORT", "8080"));
        Path data = Path.of(System.getenv().getOrDefault("WALLET_DATA", "data"));
        Wallet wallet = Wallet.open(data);
        start(wallet, port);
        System.out.println("Wallet listening on http://localhost:" + port
                + "  (data directory: " + data.toAbsolutePath() + ")");
    }

    /** Starts the server; port 0 picks a free port (used by the tests). */
    public static HttpServer start(Wallet wallet, int port) throws IOException {
        HttpServer server = HttpServer.create(new InetSocketAddress(port), 0);
        server.createContext("/", exchange -> handle(wallet, exchange));
        server.setExecutor(Executors.newFixedThreadPool(8));
        server.start();
        return server;
    }

    private static void handle(Wallet wallet, HttpExchange ex) throws IOException {
        long started = System.nanoTime();
        String method = ex.getRequestMethod();
        String path = ex.getRequestURI().getPath();
        Response r;
        try {
            r = route(wallet, ex, method, path);
        } catch (WalletException e) {
            r = new Response(statusFor(e.code()),
                    Json.obj("error", e.code().name().toLowerCase(), "message", e.getMessage()));
        } catch (BodyTooLarge e) {
            r = new Response(413, Json.obj("error", "body_too_large",
                    "message", "request body is over " + MAX_BODY_BYTES + " bytes"));
        } catch (IllegalArgumentException e) {
            r = new Response(400, Json.obj("error", "bad_request", "message", e.getMessage()));
        } catch (Exception e) {
            e.printStackTrace();
            r = new Response(500, Json.obj("error", "internal", "message", "internal error"));
        }
        send(ex, r);
        // One line per request. Never log headers: they carry API keys.
        System.out.printf("%s %s %s %d %dms%n", Instant.now(), method, path, r.status(),
                (System.nanoTime() - started) / 1_000_000);
    }

    private static Response route(Wallet wallet, HttpExchange ex, String method, String path) throws IOException {
        String[] parts = path.split("/"); // "/accounts/7/deposits" -> ["", "accounts", "7", "deposits"]
        String key = ex.getRequestHeaders().getFirst("Idempotency-Key");

        if (method.equals("GET") && path.equals("/health")) {
            return new Response(200, Json.obj("status", "ok"));
        }
        if (method.equals("POST") && path.equals("/accounts")) {
            Wallet.NewAccount a = wallet.createAccount();
            return new Response(201, Json.obj("id", a.id(), "balance", 0L, "apiKey", a.apiKey()));
        }
        if (method.equals("GET") && parts.length == 3 && parts[1].equals("accounts")) {
            long id = parseId(parts[2]);
            authorize(wallet, ex, id);
            return new Response(200, Json.obj("id", id, "balance", wallet.balance(id)));
        }
        if (method.equals("GET") && parts.length == 4 && parts[1].equals("accounts")
                && parts[3].equals("transactions")) {
            long id = parseId(parts[2]);
            authorize(wallet, ex, id);
            return new Response(200, "{\"id\":" + id + ",\"transactions\":" + toJson(wallet.history(id)) + "}");
        }
        if (method.equals("POST") && parts.length == 4 && parts[1].equals("accounts")
                && parts[3].equals("deposits")) {
            long id = parseId(parts[2]);
            authorize(wallet, ex, id);
            Map<String, Object> req = Json.parse(readBody(ex));
            long balance = wallet.deposit(id, Json.getLong(req, "amount"), key);
            return new Response(200, Json.obj("id", id, "balance", balance));
        }
        if (method.equals("POST") && path.equals("/transfers")) {
            Map<String, Object> req = Json.parse(readBody(ex));
            long from = Json.getLong(req, "from");
            authorize(wallet, ex, from); // only the owner can move money out
            Wallet.Transfer t = wallet.transfer(from, Json.getLong(req, "to"), Json.getLong(req, "amount"), key);
            return new Response(200, Json.obj("from", t.from(), "to", t.to(), "amount", t.amount(),
                    "fromBalance", t.fromBalance(), "toBalance", t.toBalance()));
        }
        return new Response(404, Json.obj("error", "no_route", "message", method + " " + path + " is not an endpoint"));
    }

    private static void authorize(Wallet wallet, HttpExchange ex, long accountId) {
        String header = ex.getRequestHeaders().getFirst("Authorization");
        String token = header != null && header.startsWith("Bearer ") ? header.substring(7).trim() : null;
        wallet.authenticate(accountId, token);
    }

    private static String toJson(List<Wallet.Entry> entries) {
        StringBuilder b = new StringBuilder("[");
        for (Wallet.Entry e : entries) {
            if (b.length() > 1) {
                b.append(',');
            }
            String time = Instant.ofEpochMilli(e.time()).toString();
            b.append(e.type().equals("deposit")
                    ? Json.obj("seq", e.seq(), "time", time, "type", e.type(), "amount", e.amount(),
                            "balanceAfter", e.balanceAfter())
                    : Json.obj("seq", e.seq(), "time", time, "type", e.type(), "amount", e.amount(),
                            "counterparty", e.counterparty(), "balanceAfter", e.balanceAfter()));
        }
        return b.append(']').toString();
    }

    private static int statusFor(WalletException.Code code) {
        return switch (code) {
            case NOT_FOUND -> 404;
            case UNAUTHORIZED -> 401;
            case INSUFFICIENT_FUNDS -> 422;
            case KEY_REUSED -> 409;
            case INVALID_AMOUNT, SAME_ACCOUNT, INVALID_KEY -> 400;
        };
    }

    private static long parseId(String raw) {
        try {
            return Long.parseLong(raw);
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("account id must be a number");
        }
    }

    /** Reads at most MAX_BODY_BYTES, so a huge body can't exhaust memory. */
    private static String readBody(HttpExchange ex) throws IOException {
        byte[] bytes = ex.getRequestBody().readNBytes(MAX_BODY_BYTES + 1);
        if (bytes.length > MAX_BODY_BYTES) {
            throw new BodyTooLarge();
        }
        return new String(bytes, StandardCharsets.UTF_8);
    }

    private static void send(HttpExchange ex, Response r) throws IOException {
        byte[] bytes = r.body().getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().set("Content-Type", "application/json");
        ex.sendResponseHeaders(r.status(), bytes.length);
        try (OutputStream out = ex.getResponseBody()) {
            out.write(bytes);
        }
    }
}
