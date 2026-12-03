package wallet;

import static wallet.WalletException.Code.INSUFFICIENT_FUNDS;
import static wallet.WalletException.Code.INVALID_AMOUNT;
import static wallet.WalletException.Code.INVALID_KEY;
import static wallet.WalletException.Code.KEY_REUSED;
import static wallet.WalletException.Code.NOT_FOUND;
import static wallet.WalletException.Code.SAME_ACCOUNT;

import java.io.Closeable;
import java.io.IOException;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * Accounts and balances, in paise (whole numbers, never floating point).
 *
 * Concurrency: every public method is synchronized on the wallet, so operations
 * run one at a time. "Check the balance, then move the money" can therefore
 * never interleave with another request, which is what keeps balances from
 * going below zero and money from appearing or disappearing. It is the
 * simplest scheme that is obviously correct; the README says what I'd do at
 * higher load.
 *
 * Durability: each change is written to the journal (and fsynced) before it is
 * applied in memory, and the journal is replayed on start-up.
 */
public final class Wallet implements Closeable {

    /** What a transfer did, including both balances afterwards. */
    public record Transfer(long from, long to, long amount, long fromBalance, long toBalance) {}

    /** The stored outcome of a request made with an Idempotency-Key. */
    private record Stored(String fingerprint, Object result, WalletException.Code error) {}

    private static final Pattern KEY_FORMAT = Pattern.compile("[A-Za-z0-9_-]{1,100}");

    private final Map<Long, Long> balances = new HashMap<>();
    private final Map<String, Stored> idempotency = new HashMap<>();
    private Journal journal; // null means memory only
    private long nextId = 1;

    private Wallet() {}

    /** A wallet that forgets everything when the process stops. */
    public static Wallet inMemory() {
        return new Wallet();
    }

    /** A wallet backed by a journal file; existing data in it is loaded. */
    public static Wallet open(Path file) throws IOException {
        Wallet wallet = new Wallet();
        int lineNo = 0;
        for (String line : Journal.recover(file)) {
            lineNo++;
            try {
                wallet.replay(line);
            } catch (RuntimeException e) {
                throw new IOException("Corrupt journal " + file + " at line " + lineNo + ": " + line, e);
            }
        }
        wallet.journal = Journal.open(file);
        return wallet;
    }

    public synchronized long createAccount() throws IOException {
        long id = nextId;
        log("C " + id);
        applyCreate(id);
        return id;
    }

    public synchronized long balance(long id) {
        return require(id);
    }

    public synchronized long deposit(long id, long amount) throws IOException {
        return deposit(id, amount, null);
    }

    /** Deposits; returns the new balance. A repeated key returns the first answer. */
    public synchronized long deposit(long id, long amount, String key) throws IOException {
        checkKey(key);
        String fingerprint = "D:" + id + ":" + amount;
        Object previous = previousResult(key, fingerprint);
        if (previous != null) {
            return (Long) previous;
        }
        checkAmount(amount);
        long balance = require(id);
        checkNoOverflow(balance, amount);

        log("D " + id + " " + amount + " " + orDash(key));
        return applyDeposit(id, amount, key);
    }

    public synchronized Transfer transfer(long from, long to, long amount) throws IOException {
        return transfer(from, to, amount, null);
    }

    /**
     * Moves money, or throws INSUFFICIENT_FUNDS and changes nothing.
     * A repeated key returns the first answer (success or refusal) without
     * moving money again.
     */
    public synchronized Transfer transfer(long from, long to, long amount, String key) throws IOException {
        checkKey(key);
        String fingerprint = "T:" + from + ":" + to + ":" + amount;
        Object previous = previousResult(key, fingerprint);
        if (previous != null) {
            return (Transfer) previous;
        }
        checkAmount(amount);
        if (from == to) {
            throw new WalletException(SAME_ACCOUNT, "cannot transfer an account to itself");
        }
        long fromBalance = require(from);
        long toBalance = require(to);

        if (fromBalance < amount) {
            if (key != null) {
                // Remember the refusal, so a retry with this key gets the same answer.
                log("R " + key + " " + fingerprint);
                applyRefusal(key, fingerprint);
            }
            throw insufficientFunds(from);
        }
        checkNoOverflow(toBalance, amount);

        log("T " + from + " " + to + " " + amount + " " + orDash(key));
        return applyTransfer(from, to, amount, key);
    }

    @Override
    public synchronized void close() throws IOException {
        if (journal != null) {
            journal.close();
        }
    }

    // ---- applying changes (shared by live requests and journal replay) ----

    private void applyCreate(long id) {
        balances.put(id, 0L);
        nextId = Math.max(nextId, id + 1);
    }

    private long applyDeposit(long id, long amount, String key) {
        long balance = balances.get(id) + amount;
        balances.put(id, balance);
        if (key != null) {
            idempotency.put(key, new Stored("D:" + id + ":" + amount, balance, null));
        }
        return balance;
    }

    private Transfer applyTransfer(long from, long to, long amount, String key) {
        long fromBalance = balances.get(from) - amount;
        long toBalance = balances.get(to) + amount;
        balances.put(from, fromBalance);
        balances.put(to, toBalance);
        Transfer result = new Transfer(from, to, amount, fromBalance, toBalance);
        if (key != null) {
            idempotency.put(key, new Stored("T:" + from + ":" + to + ":" + amount, result, null));
        }
        return result;
    }

    private void applyRefusal(String key, String fingerprint) {
        idempotency.put(key, new Stored(fingerprint, null, INSUFFICIENT_FUNDS));
    }

    private void replay(String line) {
        String[] p = line.split(" ");
        switch (p[0]) {
            case "C" -> applyCreate(Long.parseLong(p[1]));
            case "D" -> applyDeposit(Long.parseLong(p[1]), Long.parseLong(p[2]), dashToNull(p[3]));
            case "T" -> applyTransfer(Long.parseLong(p[1]), Long.parseLong(p[2]), Long.parseLong(p[3]), dashToNull(p[4]));
            case "R" -> applyRefusal(p[1], p[2]);
            default -> throw new IllegalStateException("unknown record type");
        }
    }

    // ---- helpers ----

    private void log(String line) throws IOException {
        if (journal != null) {
            journal.append(line);
        }
    }

    /** The stored answer for this key, or null if the key is new (or absent). */
    private Object previousResult(String key, String fingerprint) {
        if (key == null) {
            return null;
        }
        Stored stored = idempotency.get(key);
        if (stored == null) {
            return null;
        }
        if (!stored.fingerprint().equals(fingerprint)) {
            throw new WalletException(KEY_REUSED, "Idempotency-Key was already used for a different request");
        }
        if (stored.error() != null) {
            throw new WalletException(stored.error(), "insufficient funds (repeated request)");
        }
        return stored.result();
    }

    private long require(long id) {
        Long balance = balances.get(id);
        if (balance == null) {
            throw new WalletException(NOT_FOUND, "account " + id + " not found");
        }
        return balance;
    }

    private static void checkAmount(long amount) {
        if (amount <= 0) {
            throw new WalletException(INVALID_AMOUNT, "amount must be a positive number of paise");
        }
    }

    private static void checkNoOverflow(long balance, long amount) {
        if (balance > Long.MAX_VALUE - amount) {
            throw new WalletException(INVALID_AMOUNT, "balance would overflow");
        }
    }

    private static void checkKey(String key) {
        if (key != null && !KEY_FORMAT.matcher(key).matches()) {
            throw new WalletException(INVALID_KEY, "Idempotency-Key must be 1-100 of A-Z a-z 0-9 _ -");
        }
    }

    private static WalletException insufficientFunds(long from) {
        return new WalletException(INSUFFICIENT_FUNDS, "account " + from + " has insufficient funds");
    }

    private static String orDash(String key) {
        return key == null ? "-" : key;
    }

    private static String dashToNull(String key) {
        return "-".equals(key) ? null : key;
    }
}
