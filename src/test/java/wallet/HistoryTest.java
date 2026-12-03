package wallet;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.List;
import org.junit.jupiter.api.Test;

/** GET /accounts/{id}/transactions: recent movements, newest first. */
class HistoryTest {

    @Test
    void recordsDepositsAndTransfersOnBothSides() throws Exception {
        Wallet w = Wallet.inMemory();
        long a = w.createAccount().id();
        long b = w.createAccount().id();
        w.deposit(a, 1_000);
        w.transfer(a, b, 300);

        List<Wallet.Entry> ha = w.history(a);
        assertEquals(2, ha.size());
        assertEquals("transfer_out", ha.get(0).type()); // newest first
        assertEquals(300, ha.get(0).amount());
        assertEquals(b, ha.get(0).counterparty());
        assertEquals(700, ha.get(0).balanceAfter());
        assertEquals("deposit", ha.get(1).type());
        assertEquals(1_000, ha.get(1).balanceAfter());

        List<Wallet.Entry> hb = w.history(b);
        assertEquals(1, hb.size());
        assertEquals("transfer_in", hb.get(0).type());
        assertEquals(a, hb.get(0).counterparty());
        assertEquals(300, hb.get(0).balanceAfter());
    }

    @Test
    void refusedTransfersAreNotInHistory() throws Exception {
        Wallet w = Wallet.inMemory();
        long a = w.createAccount().id();
        long b = w.createAccount().id();
        w.deposit(a, 100);
        assertThrows(WalletException.class, () -> w.transfer(a, b, 500));

        assertEquals(1, w.history(a).size());
        assertEquals(0, w.history(b).size());
    }

    @Test
    void keepsOnlyTheMostRecentEntries() throws Exception {
        Wallet w = Wallet.inMemory();
        long a = w.createAccount().id();
        for (int i = 1; i <= Wallet.HISTORY_LIMIT + 50; i++) {
            w.deposit(a, i);
        }

        List<Wallet.Entry> h = w.history(a);
        assertEquals(Wallet.HISTORY_LIMIT, h.size());
        assertEquals(Wallet.HISTORY_LIMIT + 50, h.get(0).amount()); // newest
        assertEquals(51, h.get(h.size() - 1).amount());            // oldest kept
    }
}
