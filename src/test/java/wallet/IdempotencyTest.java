package wallet;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;

/** Stretch: a request sent twice with the same key has the effect of one. */
class IdempotencyTest {

    @Test
    void sameKeyTwiceMovesMoneyOnce() throws Exception {
        Wallet w = Wallet.inMemory();
        long a = w.createAccount().id();
        long b = w.createAccount().id();
        w.deposit(a, 1_000);

        Wallet.Transfer first = w.transfer(a, b, 300, "pay-1");
        Wallet.Transfer second = w.transfer(a, b, 300, "pay-1");

        assertEquals(first, second); // same answer both times
        assertEquals(700, w.balance(a));
        assertEquals(300, w.balance(b));
    }

    @Test
    void sameKeyTwiceDepositsOnce() throws Exception {
        Wallet w = Wallet.inMemory();
        long a = w.createAccount().id();

        assertEquals(500, w.deposit(a, 500, "dep-1"));
        assertEquals(500, w.deposit(a, 500, "dep-1"));
        assertEquals(500, w.balance(a));
    }

    @Test
    void sameKeyForADifferentRequestIsRejected() throws Exception {
        Wallet w = Wallet.inMemory();
        long a = w.createAccount().id();
        long b = w.createAccount().id();
        w.deposit(a, 1_000);
        w.transfer(a, b, 300, "pay-1");

        WalletException e = assertThrows(WalletException.class, () -> w.transfer(a, b, 999, "pay-1"));

        assertEquals(WalletException.Code.KEY_REUSED, e.code());
        assertEquals(700, w.balance(a));
    }

    @Test
    void refusedRequestStaysRefusedOnRetry() throws Exception {
        Wallet w = Wallet.inMemory();
        long a = w.createAccount().id();
        long b = w.createAccount().id();
        w.deposit(a, 100);
        assertThrows(WalletException.class, () -> w.transfer(a, b, 500, "pay-2"));

        w.deposit(a, 1_000); // now there would be enough...
        WalletException e = assertThrows(WalletException.class, () -> w.transfer(a, b, 500, "pay-2"));

        assertEquals(WalletException.Code.INSUFFICIENT_FUNDS, e.code()); // ...but a retry repeats the first answer
        assertEquals(1_100, w.balance(a));
    }

    @Test
    void sameKeySentConcurrentlyMovesMoneyOnce() throws Exception {
        Wallet w = Wallet.inMemory();
        long a = w.createAccount().id();
        long b = w.createAccount().id();
        w.deposit(a, 1_000);

        ExecutorService pool = Executors.newFixedThreadPool(16);
        List<Callable<Wallet.Transfer>> calls = new ArrayList<>();
        for (int i = 0; i < 50; i++) {
            calls.add(() -> w.transfer(a, b, 100, "same-key"));
        }
        for (Future<Wallet.Transfer> f : pool.invokeAll(calls)) {
            f.get(); // all succeed with the same stored answer
        }
        pool.shutdown();

        assertEquals(900, w.balance(a));
        assertEquals(100, w.balance(b));
    }

    @Test
    void keyExpiresAfterTtl() throws Exception {
        AtomicLong now = new AtomicLong(1_000_000);
        Wallet w = Wallet.inMemory(new Wallet.Config(now::get, Duration.ofHours(24), 10_000));
        long a = w.createAccount().id();
        long b = w.createAccount().id();
        w.deposit(a, 1_000);

        w.transfer(a, b, 100, "k");
        now.addAndGet(Duration.ofHours(24).toMillis() - 1);
        w.transfer(a, b, 100, "k"); // still remembered: no second transfer
        assertEquals(900, w.balance(a));

        now.addAndGet(1);           // 24 hours have passed
        w.transfer(a, b, 100, "k"); // forgotten: treated as a new request
        assertEquals(800, w.balance(a));
    }

    @Test
    void keysAreScopedPerAccount() throws Exception {
        Wallet w = Wallet.inMemory();
        long a = w.createAccount().id();
        long b = w.createAccount().id();
        long c = w.createAccount().id();
        w.deposit(a, 1_000);
        w.deposit(b, 1_000);

        w.transfer(a, c, 100, "order-1");
        w.transfer(b, c, 100, "order-1"); // another client picking the same key is not a repeat

        assertEquals(200, w.balance(c));
    }
}
