package wallet;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;

/** Stretch: data survives a restart. "Restart" = close the wallet, open a new one on the same directory. */
class PersistenceTest {

    @Test
    void balancesSurviveRestart() throws Exception {
        Path dir = Files.createTempDirectory("wallet");
        long a;
        long b;
        try (Wallet w = Wallet.open(dir)) {
            a = w.createAccount().id();
            b = w.createAccount().id();
            w.deposit(a, 1_000);
            w.transfer(a, b, 250);
            assertThrows(WalletException.class, () -> w.transfer(b, a, 9_999)); // refused, not logged
        }

        try (Wallet w = Wallet.open(dir)) {
            assertEquals(750, w.balance(a));
            assertEquals(250, w.balance(b));
            assertEquals(2, w.history(a).size());
            long c = w.createAccount().id();
            assertEquals(b + 1, c); // ids keep counting, no reuse
        }
    }

    @Test
    void idempotencyKeysSurviveRestart() throws Exception {
        Path dir = Files.createTempDirectory("wallet");
        long a;
        long b;
        try (Wallet w = Wallet.open(dir)) {
            a = w.createAccount().id();
            b = w.createAccount().id();
            w.deposit(a, 1_000, "dep-1");
            w.transfer(a, b, 400, "pay-1");
        }

        try (Wallet w = Wallet.open(dir)) {
            w.deposit(a, 1_000, "dep-1");     // retried after restart
            w.transfer(a, b, 400, "pay-1");   // retried after restart
            assertEquals(600, w.balance(a));
            assertEquals(400, w.balance(b));
        }
    }

    @Test
    void halfWrittenLastLineIsIgnored() throws Exception {
        Path dir = Files.createTempDirectory("wallet");
        long a;
        try (Wallet w = Wallet.open(dir)) {
            a = w.createAccount().id();
            w.deposit(a, 500);
        }
        // Simulate a crash in the middle of writing the next record.
        Files.writeString(dir.resolve("journal.log"), "3 1700000000000 D 1 99",
                StandardCharsets.UTF_8, StandardOpenOption.APPEND);

        try (Wallet w = Wallet.open(dir)) {
            assertEquals(500, w.balance(a));
            w.deposit(a, 1); // new records still append cleanly
        }
        try (Wallet w = Wallet.open(dir)) {
            assertEquals(501, w.balance(a));
        }
    }

    @Test
    void compactionKeepsEverythingAndArchivesTheJournal() throws Exception {
        Path dir = Files.createTempDirectory("wallet");
        Wallet.Config config = new Wallet.Config(System::currentTimeMillis, Duration.ofHours(24), 5);
        long a;
        long b;
        try (Wallet w = Wallet.open(dir, config)) {
            a = w.createAccount().id();
            b = w.createAccount().id();
            w.deposit(a, 10_000);
            for (int i = 0; i < 20; i++) {
                w.transfer(a, b, 10, "t" + i);
            }
        }

        assertTrue(Files.exists(dir.resolve("snapshot")), "no snapshot written");
        assertTrue(archiveCount(dir) >= 3, "journals were not archived");
        assertTrue(Files.readAllLines(dir.resolve("journal.log")).size() <= 5, "journal was not reset");

        try (Wallet w = Wallet.open(dir, config)) {
            assertEquals(9_800, w.balance(a));
            assertEquals(200, w.balance(b));
            assertEquals(21, w.history(a).size());
            w.transfer(a, b, 10, "t3"); // key from before the snapshot: not applied again
            assertEquals(9_800, w.balance(a));
        }
    }

    @Test
    void crashBetweenSnapshotAndArchiveDoesNotApplyTwice() throws Exception {
        Path dir = Files.createTempDirectory("wallet");
        Wallet.Config config = new Wallet.Config(System::currentTimeMillis, Duration.ofHours(24), 1_000_000);
        Path journal = dir.resolve("journal.log");
        long a;
        long b;
        try (Wallet w = Wallet.open(dir, config)) {
            a = w.createAccount().id();
            b = w.createAccount().id();
            w.compact(); // first snapshot: the accounts exist
            w.deposit(a, 1_000, "d1");
            w.transfer(a, b, 300);
            Files.copy(journal, dir.resolve("backup")); // journal now holds just the deposit and transfer
            w.compact();
        }
        // Put the old journal back, as if we crashed after saving the snapshot
        // but before the journal was archived.
        Files.copy(dir.resolve("backup"), journal, StandardCopyOption.REPLACE_EXISTING);

        try (Wallet w = Wallet.open(dir, config)) {
            assertEquals(700, w.balance(a)); // not 1,400: the old records were skipped
            assertEquals(300, w.balance(b)); // not 600
            assertEquals(1_000, w.deposit(a, 1_000, "d1")); // key still remembered
            w.transfer(a, b, 100);
        }
        try (Wallet w = Wallet.open(dir, config)) {
            assertEquals(600, w.balance(a));
            assertEquals(400, w.balance(b));
        }
    }

    private static long archiveCount(Path dir) throws Exception {
        try (Stream<Path> files = Files.list(dir)) {
            return files.filter(p -> p.getFileName().toString().endsWith(".archive")).count();
        }
    }
}
