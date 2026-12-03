package wallet;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;

/** Each account has a secret API key; only its owner can use the account. */
class AuthTest {

    @Test
    void rightKeyIsAccepted() throws Exception {
        Wallet w = Wallet.inMemory();
        Wallet.NewAccount a = w.createAccount();

        w.authenticate(a.id(), a.apiKey()); // does not throw
    }

    @Test
    void wrongMissingOrOtherAccountsKeyIsRejected() throws Exception {
        Wallet w = Wallet.inMemory();
        Wallet.NewAccount a = w.createAccount();
        Wallet.NewAccount b = w.createAccount();

        assertUnauthorized(w, a.id(), "wk_guess");
        assertUnauthorized(w, a.id(), null);
        assertUnauthorized(w, a.id(), b.apiKey()); // b's key doesn't open a
        assertUnauthorized(w, 999, a.apiKey());    // unknown account looks the same as a wrong key
    }

    @Test
    void keyIsNotStoredInPlainText() throws Exception {
        Path dir = Files.createTempDirectory("wallet");
        String key;
        try (Wallet w = Wallet.open(dir)) {
            key = w.createAccount().apiKey();
        }
        String onDisk = Files.readString(dir.resolve("journal.log"));
        assertTrue(!onDisk.contains(key), "API key was written to disk");
    }

    @Test
    void keySurvivesRestart() throws Exception {
        Path dir = Files.createTempDirectory("wallet");
        Wallet.NewAccount a;
        try (Wallet w = Wallet.open(dir)) {
            a = w.createAccount();
        }
        try (Wallet w = Wallet.open(dir)) {
            w.authenticate(a.id(), a.apiKey());
        }
    }

    private static void assertUnauthorized(Wallet w, long id, String key) {
        WalletException e = assertThrows(WalletException.class, () -> w.authenticate(id, key));
        assertEquals(WalletException.Code.UNAUTHORIZED, e.code());
    }
}
