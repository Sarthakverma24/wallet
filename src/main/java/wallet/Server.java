package wallet;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.Map;
import java.util.concurrent.Executors;

/**
 * HTTP layer over {@link Wallet}, using the JDK's built-in server.
 *
 *   POST /accounts                          -> 201 {"id","balance"}
 *   GET  /accounts/{id}                     -> 200 {"id","balance"}
 *   POST /accounts/{id}/deposits {amount}   -> 200 {"id","balance"}
 *   POST /transfers {from,to,amount}        -> 200 {"from","to","amount","fromBalance","toBalance"}
 *
 * Deposits and transfers accept an optional Idempotency-Key header.
 */
public final class Server {

    private Server() {}

    public static void main(String[] args) throws IOException {
        int port = Integer.parseInt(System.getenv().getOrDefault("PORT", "8080"));
        Path data = Path.of(System.getenv().getOrDefault("WALLET_DATA", "wallet.journal"));
        Wallet wallet = Wallet.open(data);
        start(wallet, port);
        System.out.println("Wallet listening on http://localhost:" + port
                + "  (data file: " + data.toAbsolutePath() + ")");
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
        int status;
        String body;
        try {
            String method = ex.getRequestMethod();
            String path = ex.getRequestURI().getPath();
            String key = ex.getRequestHeaders().getFirst("Idempotency-Key");
            String[] parts = path.split("/"); // "/accounts/7/deposits" -> ["", "accounts", "7", "deposits"]

            if (method.equals("POST") && path.equals("/accounts")) {
                long id = wallet.createAccount();
                status = 201;
                body = Json.obj("id", id, "balance", 0L);

            } else if (method.equals("GET") && parts.length == 3 && parts[1].equals("accounts")) {
                long id = parseId(parts[2]);
                status = 200;
                body = Json.obj("id", id, "balance", wallet.balance(id));

            } else if (method.equals("POST") && parts.length == 4
                    && parts[1].equals("accounts") && parts[3].equals("deposits")) {
                long id = parseId(parts[2]);
                Map<String, Object> req = Json.parse(readBody(ex));
                long balance = wallet.deposit(id, Json.getLong(req, "amount"), key);
                status = 200;
                body = Json.obj("id", id, "balance", balance);

            } else if (method.equals("POST") && path.equals("/transfers")) {
                Map<String, Object> req = Json.parse(readBody(ex));
                Wallet.Transfer t = wallet.transfer(
                        Json.getLong(req, "from"), Json.getLong(req, "to"), Json.getLong(req, "amount"), key);
                status = 200;
                body = Json.obj("from", t.from(), "to", t.to(), "amount", t.amount(),
                        "fromBalance", t.fromBalance(), "toBalance", t.toBalance());

            } else {
                status = 404;
                body = Json.obj("error", "no_route", "message", method + " " + path + " is not an endpoint");
            }
        } catch (WalletException e) {
            status = statusFor(e.code());
            body = Json.obj("error", e.code().name().toLowerCase(), "message", e.getMessage());
        } catch (IllegalArgumentException e) {
            status = 400;
            body = Json.obj("error", "bad_request", "message", e.getMessage());
        } catch (Exception e) {
            e.printStackTrace();
            status = 500;
            body = Json.obj("error", "internal", "message", "internal error");
        }
        send(ex, status, body);
    }

    private static int statusFor(WalletException.Code code) {
        return switch (code) {
            case NOT_FOUND -> 404;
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

    private static String readBody(HttpExchange ex) throws IOException {
        return new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
    }

    private static void send(HttpExchange ex, int status, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().set("Content-Type", "application/json");
        ex.sendResponseHeaders(status, bytes.length);
        try (OutputStream out = ex.getResponseBody()) {
            out.write(bytes);
        }
    }
}
