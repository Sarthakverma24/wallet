package wallet;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import org.junit.jupiter.api.Test;

/** Stretch: data survives a restart. "Restart" = close the wallet, open a new one on the same file. */
class PersistenceTest {

    @Test
    void balancesSurviveRestart() throws Exception {
        Path file = Files.createTempDirectory("wallet").resolve("wallet.journal");
        long a;
        long b;
        try (Wallet w = Wallet.open(file)) {
            a = w.createAccount();
            b = w.createAccount();
            w.deposit(a, 1_000);
            w.transfer(a, b, 250);
            assertThrows(WalletException.class, () -> w.transfer(b, a, 9_999)); // refused, not logged
        }

        try (Wallet w = Wallet.open(file)) {
            assertEquals(750, w.balance(a));
            assertEquals(250, w.balance(b));
            long c = w.createAccount();
            assertEquals(b + 1, c); // ids keep counting, no reuse
        }
    }

    @Test
    void idempotencyKeysSurviveRestart() throws Exception {
        Path file = Files.createTempDirectory("wallet").resolve("wallet.journal");
        long a;
        long b;
        try (Wallet w = Wallet.open(file)) {
            a = w.createAccount();
            b = w.createAccount();
            w.deposit(a, 1_000, "dep-1");
            w.transfer(a, b, 400, "pay-1");
        }

        try (Wallet w = Wallet.open(file)) {
            w.deposit(a, 1_000, "dep-1");     // retried after restart
            w.transfer(a, b, 400, "pay-1");   // retried after restart
            assertEquals(600, w.balance(a));
            assertEquals(400, w.balance(b));
        }
    }

    @Test
    void halfWrittenLastLineIsIgnored() throws Exception {
        Path file = Files.createTempDirectory("wallet").resolve("wallet.journal");
        long a;
        try (Wallet w = Wallet.open(file)) {
            a = w.createAccount();
            w.deposit(a, 500);
        }
        // Simulate a crash in the middle of writing the next record.
        Files.writeString(file, "D 1 99", StandardCharsets.UTF_8, StandardOpenOption.APPEND);

        try (Wallet w = Wallet.open(file)) {
            assertEquals(500, w.balance(a));
            w.deposit(a, 1); // new records still append cleanly
        }
        try (Wallet w = Wallet.open(file)) {
            assertEquals(501, w.balance(a));
        }
    }
}
