package wallet;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import org.junit.jupiter.api.Test;

/** The core: the two required tests first, then the edge cases. */
class WalletTest {

    @Test
    void transferThatWorks() throws Exception {
        Wallet w = Wallet.inMemory();
        long a = w.createAccount().id();
        long b = w.createAccount().id();
        w.deposit(a, 1_000);

        Wallet.Transfer t = w.transfer(a, b, 300);

        assertEquals(700, t.fromBalance());
        assertEquals(300, t.toBalance());
        assertEquals(700, w.balance(a));
        assertEquals(300, w.balance(b));
    }

    @Test
    void transferThatIsRefused() throws Exception {
        Wallet w = Wallet.inMemory();
        long a = w.createAccount().id();
        long b = w.createAccount().id();
        w.deposit(a, 100);

        WalletException e = assertThrows(WalletException.class, () -> w.transfer(a, b, 101));

        assertEquals(WalletException.Code.INSUFFICIENT_FUNDS, e.code());
        assertEquals(100, w.balance(a)); // nothing moved
        assertEquals(0, w.balance(b));
    }

    @Test
    void transferOfExactBalanceLeavesZero() throws Exception {
        Wallet w = Wallet.inMemory();
        long a = w.createAccount().id();
        long b = w.createAccount().id();
        w.deposit(a, 500);

        w.transfer(a, b, 500);

        assertEquals(0, w.balance(a));
        assertEquals(500, w.balance(b));
    }

    @Test
    void rejectsZeroAndNegativeAmounts() throws Exception {
        Wallet w = Wallet.inMemory();
        long a = w.createAccount().id();
        long b = w.createAccount().id();
        w.deposit(a, 100);

        assertEquals(WalletException.Code.INVALID_AMOUNT,
                assertThrows(WalletException.class, () -> w.deposit(a, 0)).code());
        assertEquals(WalletException.Code.INVALID_AMOUNT,
                assertThrows(WalletException.class, () -> w.transfer(a, b, -50)).code());
        assertEquals(100, w.balance(a));
    }

    @Test
    void rejectsUnknownAndSameAccount() throws Exception {
        Wallet w = Wallet.inMemory();
        long a = w.createAccount().id();
        w.deposit(a, 100);

        assertEquals(WalletException.Code.NOT_FOUND,
                assertThrows(WalletException.class, () -> w.transfer(a, 999, 10)).code());
        assertEquals(WalletException.Code.SAME_ACCOUNT,
                assertThrows(WalletException.class, () -> w.transfer(a, a, 10)).code());
        assertEquals(100, w.balance(a));
    }

    @Test
    void rejectsDepositThatWouldOverflow() throws Exception {
        Wallet w = Wallet.inMemory();
        long a = w.createAccount().id();
        w.deposit(a, Long.MAX_VALUE);

        assertEquals(WalletException.Code.INVALID_AMOUNT,
                assertThrows(WalletException.class, () -> w.deposit(a, 1)).code());
        assertEquals(Long.MAX_VALUE, w.balance(a));
    }
}
