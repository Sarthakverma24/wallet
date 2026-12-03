package wallet;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

/** Stretch: transfers at the same time never create or destroy money. */
class ConcurrencyTest {

    private static final int ACCOUNTS = 5;
    private static final long START_BALANCE = 10_000;
    private static final int THREADS = 32;
    private static final int TRANSFERS_PER_THREAD = 500;

    @Test
    void concurrentTransfersConserveMoney() throws Exception {
        Wallet w = Wallet.inMemory();
        long[] ids = new long[ACCOUNTS];
        for (int i = 0; i < ACCOUNTS; i++) {
            ids[i] = w.createAccount().id();
            w.deposit(ids[i], START_BALANCE);
        }

        AtomicInteger succeeded = new AtomicInteger();
        AtomicInteger refused = new AtomicInteger();
        CountDownLatch go = new CountDownLatch(1); // release all threads together
        ExecutorService pool = Executors.newFixedThreadPool(THREADS);
        List<Callable<Void>> jobs = new ArrayList<>();
        for (int t = 0; t < THREADS; t++) {
            jobs.add(() -> {
                go.await();
                ThreadLocalRandom rnd = ThreadLocalRandom.current();
                for (int n = 0; n < TRANSFERS_PER_THREAD; n++) {
                    long from = ids[rnd.nextInt(ACCOUNTS)];
                    long to = ids[rnd.nextInt(ACCOUNTS)];
                    if (from == to) {
                        continue;
                    }
                    try {
                        // Large amounts so plenty of transfers hit the "insufficient funds" path.
                        w.transfer(from, to, 1 + rnd.nextInt(8_000));
                        succeeded.incrementAndGet();
                    } catch (WalletException e) {
                        assertEquals(WalletException.Code.INSUFFICIENT_FUNDS, e.code());
                        refused.incrementAndGet();
                    }
                }
                return null;
            });
        }
        List<Future<Void>> futures = new ArrayList<>();
        for (Callable<Void> job : jobs) {
            futures.add(pool.submit(job));
        }
        go.countDown();
        for (Future<Void> f : futures) {
            f.get(); // rethrows any assertion failure from a worker
        }
        pool.shutdown();

        long total = 0;
        for (long id : ids) {
            long balance = w.balance(id);
            assertTrue(balance >= 0, "account " + id + " went negative: " + balance);
            total += balance;
        }
        assertEquals(ACCOUNTS * START_BALANCE, total, "money appeared or disappeared");
        assertTrue(succeeded.get() > 0 && refused.get() > 0,
                "test should exercise both paths: ok=" + succeeded + " refused=" + refused);
    }
}
