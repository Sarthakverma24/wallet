package wallet;

import static wallet.WalletException.Code.INSUFFICIENT_FUNDS;
import static wallet.WalletException.Code.INVALID_AMOUNT;
import static wallet.WalletException.Code.INVALID_KEY;
import static wallet.WalletException.Code.KEY_REUSED;
import static wallet.WalletException.Code.NOT_FOUND;
import static wallet.WalletException.Code.SAME_ACCOUNT;
import static wallet.WalletException.Code.UNAUTHORIZED;

import java.io.Closeable;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.function.LongSupplier;
import java.util.regex.Pattern;

/**
 * Accounts and balances, in paise (whole numbers, never floating point).
 *
 * Concurrency: every public method is synchronized on the wallet, so operations
 * run one at a time. "Check the balance, then move the money" can therefore
 * never interleave with another request, which is what keeps balances from
 * going below zero and money from appearing or disappearing.
 *
 * Durability: every change gets a sequence number and is written to the
 * journal (and fsynced) before it is applied in memory. Every
 * {@code compactEvery} changes the whole state is saved to a snapshot and the
 * journal is archived (kept as the audit trail, not deleted). Start-up loads
 * the snapshot and replays only journal records newer than it, so a crash in
 * the middle of compaction can never apply a change twice.
 *
 * Files in the data directory:
 *   journal.log             changes since the last snapshot
 *   snapshot                full state up to a sequence number
 *   journal-SEQ.archive     older journals (audit trail)
 */
public final class Wallet implements Closeable {

    /** Returned once, when an account is created. Only a hash of the key is stored. */
    public record NewAccount(long id, String apiKey) {}

    /** What a transfer did, including both balances afterwards. */
    public record Transfer(long from, long to, long amount, long fromBalance, long toBalance) {}

    /** One movement in an account's history. counterparty is 0 for deposits. */
    public record Entry(long seq, long time, String type, long amount, long counterparty, long balanceAfter) {}

    /** Tunables; tests pass their own clock and small numbers. */
    public record Config(LongSupplier clock, Duration keyTtl, int compactEvery) {
        public static Config defaults() {
            return new Config(System::currentTimeMillis, Duration.ofHours(24), 10_000);
        }
    }

    /** How many recent movements each account keeps for GET .../transactions. */
    public static final int HISTORY_LIMIT = 100;

    private static final Pattern KEY_FORMAT = Pattern.compile("[A-Za-z0-9_-]{1,100}");
    private static final SecureRandom RANDOM = new SecureRandom();

    private static final class Account {
        long balance;
        final String keyHash; // hex SHA-256 of the API key
        final ArrayDeque<Entry> history = new ArrayDeque<>();

        Account(String keyHash) {
            this.keyHash = keyHash;
        }
    }

    /** The stored outcome of a request made with an Idempotency-Key. */
    private record Stored(String fingerprint, long time, Object result, WalletException.Code error) {}

    private final Map<Long, Account> accounts = new TreeMap<>();
    private final Map<String, Stored> idempotency = new HashMap<>(); // "accountId/key" -> outcome
    private final Config config;
    private final Path dir; // null means memory only
    private Journal journal;
    private long nextId = 1;
    private long seq = 0;          // sequence number of the last change
    private long snapshotSeq = 0;  // last change included in the snapshot
    private int sinceSnapshot = 0; // changes since then

    private Wallet(Config config, Path dir) {
        this.config = config;
        this.dir = dir;
    }

    /** A wallet that forgets everything when the process stops. */
    public static Wallet inMemory() {
        return inMemory(Config.defaults());
    }

    public static Wallet inMemory(Config config) {
        return new Wallet(config, null);
    }

    /** A wallet stored in a directory; existing data in it is loaded. */
    public static Wallet open(Path dir) throws IOException {
        return open(dir, Config.defaults());
    }

    public static Wallet open(Path dir, Config config) throws IOException {
        Files.createDirectories(dir);
        Wallet wallet = new Wallet(config, dir);
        wallet.load();
        wallet.journal = Journal.open(wallet.journalFile());
        return wallet;
    }

    // ---- the API ----

    /** Creates an account and its API key. The key is returned here and never again. */
    public synchronized NewAccount createAccount() throws IOException {
        byte[] secret = new byte[24];
        RANDOM.nextBytes(secret);
        String apiKey = "wk_" + Base64.getUrlEncoder().withoutPadding().encodeToString(secret);
        String hash = sha256(apiKey);
        long id = nextId;
        append("C " + id + " " + hash);
        applyCreate(id, hash);
        return new NewAccount(id, apiKey);
    }

    /** Throws UNAUTHORIZED unless apiKey belongs to account id. Unknown accounts look the same as wrong keys. */
    public synchronized void authenticate(long id, String apiKey) {
        Account account = accounts.get(id);
        boolean ok = account != null && apiKey != null
                && MessageDigest.isEqual( // constant time, so timing doesn't leak the hash
                        account.keyHash.getBytes(StandardCharsets.US_ASCII),
                        sha256(apiKey).getBytes(StandardCharsets.US_ASCII));
        if (!ok) {
            throw new WalletException(UNAUTHORIZED, "missing or wrong API key for account " + id);
        }
    }

    public synchronized long balance(long id) {
        return require(id).balance;
    }

    /** The most recent movements, newest first (at most HISTORY_LIMIT). */
    public synchronized List<Entry> history(long id) {
        List<Entry> list = new ArrayList<>(require(id).history);
        Collections.reverse(list);
        return list;
    }

    public synchronized long deposit(long id, long amount) throws IOException {
        return deposit(id, amount, null);
    }

    /** Deposits; returns the new balance. A repeated key returns the first answer. */
    public synchronized long deposit(long id, long amount, String key) throws IOException {
        checkKey(key);
        Object previous = previousResult(scope(id, key), "D:" + id + ":" + amount);
        if (previous != null) {
            return (Long) previous;
        }
        checkAmount(amount);
        long balance = require(id).balance;
        checkNoOverflow(balance, amount);

        long time = append("D " + id + " " + amount + " " + orDash(key));
        return applyDeposit(seq, time, id, amount, key);
    }

    public synchronized Transfer transfer(long from, long to, long amount) throws IOException {
        return transfer(from, to, amount, null);
    }

    /**
     * Moves money, or throws INSUFFICIENT_FUNDS and changes nothing.
     * A repeated key returns the first answer (success or refusal) without
     * moving money again. Keys belong to the sending account.
     */
    public synchronized Transfer transfer(long from, long to, long amount, String key) throws IOException {
        checkKey(key);
        String fingerprint = "T:" + from + ":" + to + ":" + amount;
        Object previous = previousResult(scope(from, key), fingerprint);
        if (previous != null) {
            return (Transfer) previous;
        }
        checkAmount(amount);
        if (from == to) {
            throw new WalletException(SAME_ACCOUNT, "cannot transfer an account to itself");
        }
        long fromBalance = require(from).balance;
        long toBalance = require(to).balance;

        if (fromBalance < amount) {
            if (key != null) {
                // Remember the refusal, so a retry with this key gets the same answer.
                long time = append("R " + from + " " + key + " " + fingerprint);
                applyRefusal(time, from, key, fingerprint);
            }
            throw new WalletException(INSUFFICIENT_FUNDS, "account " + from + " has insufficient funds");
        }
        checkNoOverflow(toBalance, amount);

        long time = append("T " + from + " " + to + " " + amount + " " + orDash(key));
        return applyTransfer(seq, time, from, to, amount, key);
    }

    @Override
    public synchronized void close() throws IOException {
        if (journal != null) {
            journal.close();
        }
    }

    // ---- writing changes ----

    /** Journals one change (after compacting if due) and returns its timestamp. */
    private long append(String record) throws IOException {
        if (dir != null && sinceSnapshot >= config.compactEvery()) {
            compact();
        }
        long next = seq + 1;
        long time = now();
        if (journal != null) {
            journal.append(next + " " + time + " " + record);
        }
        seq = next;
        sinceSnapshot++;
        return time;
    }

    /**
     * Saves the full state to the snapshot, then archives the journal.
     * Order matters: if we crash after the snapshot but before the archive,
     * the old records are still in journal.log, but their sequence numbers are
     * covered by the snapshot, so start-up skips them.
     */
    synchronized void compact() throws IOException {
        if (dir == null || sinceSnapshot == 0) {
            return;
        }
        purgeExpiredKeys();
        Journal.writeAtomically(snapshotFile(), snapshotLines());
        snapshotSeq = seq;
        sinceSnapshot = 0;

        journal.close();
        try {
            Files.move(journalFile(), dir.resolve("journal-" + seq + ".archive"));
        } finally {
            journal = Journal.open(journalFile());
        }
    }

    // ---- applying changes (shared by live requests and start-up) ----

    private void applyCreate(long id, String keyHash) {
        accounts.put(id, new Account(keyHash));
        nextId = Math.max(nextId, id + 1);
    }

    private long applyDeposit(long s, long time, long id, long amount, String key) {
        Account account = accounts.get(id);
        account.balance += amount;
        addHistory(account, new Entry(s, time, "deposit", amount, 0, account.balance));
        if (key != null) {
            idempotency.put(scope(id, key), new Stored("D:" + id + ":" + amount, time, account.balance, null));
        }
        return account.balance;
    }

    private Transfer applyTransfer(long s, long time, long from, long to, long amount, String key) {
        Account a = accounts.get(from);
        Account b = accounts.get(to);
        a.balance -= amount;
        b.balance += amount;
        addHistory(a, new Entry(s, time, "transfer_out", amount, to, a.balance));
        addHistory(b, new Entry(s, time, "transfer_in", amount, from, b.balance));
        Transfer result = new Transfer(from, to, amount, a.balance, b.balance);
        if (key != null) {
            idempotency.put(scope(from, key), new Stored("T:" + from + ":" + to + ":" + amount, time, result, null));
        }
        return result;
    }

    private void applyRefusal(long time, long from, String key, String fingerprint) {
        idempotency.put(scope(from, key), new Stored(fingerprint, time, null, INSUFFICIENT_FUNDS));
    }

    private static void addHistory(Account account, Entry entry) {
        account.history.addLast(entry);
        if (account.history.size() > HISTORY_LIMIT) {
            account.history.removeFirst();
        }
    }

    // ---- start-up ----

    private void load() throws IOException {
        if (Files.exists(snapshotFile())) {
            loadSnapshot(Files.readAllLines(snapshotFile(), StandardCharsets.UTF_8));
        }
        int lineNo = 0;
        for (String line : Journal.recover(journalFile())) {
            lineNo++;
            try {
                replay(line);
            } catch (RuntimeException e) {
                throw new IOException("Corrupt journal at line " + lineNo + ": " + line, e);
            }
        }
    }

    private void replay(String line) {
        String[] p = line.split(" ");
        long s = Long.parseLong(p[0]);
        if (s <= snapshotSeq) {
            return; // already in the snapshot
        }
        long time = Long.parseLong(p[1]);
        switch (p[2]) {
            case "C" -> applyCreate(Long.parseLong(p[3]), p[4]);
            case "D" -> applyDeposit(s, time, Long.parseLong(p[3]), Long.parseLong(p[4]), dashToNull(p[5]));
            case "T" -> applyTransfer(s, time, Long.parseLong(p[3]), Long.parseLong(p[4]),
                    Long.parseLong(p[5]), dashToNull(p[6]));
            case "R" -> applyRefusal(time, Long.parseLong(p[3]), p[4], p[5]);
            default -> throw new IllegalStateException("unknown record type");
        }
        seq = s;
        sinceSnapshot++;
    }

    /*
     * Snapshot format, one item per line:
     *   SNAPSHOT <lastSeq> <nextId>
     *   A <id> <balance> <keyHash>
     *   H <id> <seq> <time> <type> <amount> <counterparty> <balanceAfter>
     *   K <account/key> <time> <fingerprint> R | D <balance> | T <from> <to> <amount> <fromBal> <toBal>
     *   END
     */
    private List<String> snapshotLines() {
        List<String> lines = new ArrayList<>();
        lines.add("SNAPSHOT " + seq + " " + nextId);
        accounts.forEach((id, a) -> {
            lines.add("A " + id + " " + a.balance + " " + a.keyHash);
            for (Entry e : a.history) {
                lines.add("H " + id + " " + e.seq() + " " + e.time() + " " + e.type() + " "
                        + e.amount() + " " + e.counterparty() + " " + e.balanceAfter());
            }
        });
        idempotency.forEach((key, s) -> {
            String outcome;
            if (s.error() != null) {
                outcome = "R";
            } else if (s.result() instanceof Transfer t) {
                outcome = "T " + t.from() + " " + t.to() + " " + t.amount() + " " + t.fromBalance() + " " + t.toBalance();
            } else {
                outcome = "D " + s.result();
            }
            lines.add("K " + key + " " + s.time() + " " + s.fingerprint() + " " + outcome);
        });
        lines.add("END");
        return lines;
    }

    private void loadSnapshot(List<String> lines) throws IOException {
        if (lines.isEmpty() || !lines.get(lines.size() - 1).equals("END")) {
            throw new IOException("snapshot is incomplete");
        }
        try {
            for (String line : lines) {
                String[] p = line.split(" ");
                switch (p[0]) {
                    case "SNAPSHOT" -> {
                        seq = snapshotSeq = Long.parseLong(p[1]);
                        nextId = Long.parseLong(p[2]);
                    }
                    case "A" -> {
                        Account a = new Account(p[3]);
                        a.balance = Long.parseLong(p[2]);
                        accounts.put(Long.parseLong(p[1]), a);
                    }
                    case "H" -> accounts.get(Long.parseLong(p[1])).history.addLast(new Entry(
                            Long.parseLong(p[2]), Long.parseLong(p[3]), p[4], Long.parseLong(p[5]),
                            Long.parseLong(p[6]), Long.parseLong(p[7])));
                    case "K" -> {
                        long time = Long.parseLong(p[2]);
                        Stored s = switch (p[4]) {
                            case "R" -> new Stored(p[3], time, null, INSUFFICIENT_FUNDS);
                            case "D" -> new Stored(p[3], time, Long.parseLong(p[5]), null);
                            case "T" -> new Stored(p[3], time, new Transfer(Long.parseLong(p[5]),
                                    Long.parseLong(p[6]), Long.parseLong(p[7]), Long.parseLong(p[8]),
                                    Long.parseLong(p[9])), null);
                            default -> throw new IllegalStateException("unknown outcome");
                        };
                        idempotency.put(p[1], s);
                    }
                    case "END" -> { }
                    default -> throw new IllegalStateException("unknown line type");
                }
            }
        } catch (RuntimeException e) {
            throw new IOException("Corrupt snapshot", e);
        }
    }

    // ---- helpers ----

    /** The stored answer for this key, or null if the key is new, expired or absent. */
    private Object previousResult(String scopedKey, String fingerprint) {
        if (scopedKey == null) {
            return null;
        }
        Stored stored = idempotency.get(scopedKey);
        if (stored == null) {
            return null;
        }
        if (isExpired(stored)) {
            idempotency.remove(scopedKey);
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

    private boolean isExpired(Stored stored) {
        return now() - stored.time() >= config.keyTtl().toMillis();
    }

    private void purgeExpiredKeys() {
        idempotency.values().removeIf(this::isExpired);
    }

    /** Idempotency keys belong to one account, so two clients can't collide. */
    private static String scope(long accountId, String key) {
        return key == null ? null : accountId + "/" + key;
    }

    private Account require(long id) {
        Account account = accounts.get(id);
        if (account == null) {
            throw new WalletException(NOT_FOUND, "account " + id + " not found");
        }
        return account;
    }

    private long now() {
        return config.clock().getAsLong();
    }

    private Path journalFile() {
        return dir.resolve("journal.log");
    }

    private Path snapshotFile() {
        return dir.resolve("snapshot");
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

    private static String sha256(String text) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e); // every JDK has SHA-256
        }
    }

    private static String orDash(String key) {
        return key == null ? "-" : key;
    }

    private static String dashToNull(String key) {
        return "-".equals(key) ? null : key;
    }
}
