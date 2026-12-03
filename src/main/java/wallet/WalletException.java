package wallet;

/** A request the wallet refuses. The code decides the HTTP status. */
public final class WalletException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    public enum Code {
        NOT_FOUND,           // no such account
        UNAUTHORIZED,        // missing or wrong API key
        INVALID_AMOUNT,      // zero, negative, or would overflow
        SAME_ACCOUNT,        // transfer to itself
        INSUFFICIENT_FUNDS,  // transfer would take a balance below zero
        INVALID_KEY,         // malformed Idempotency-Key
        KEY_REUSED           // same Idempotency-Key, different request
    }

    private final Code code;

    public WalletException(Code code, String message) {
        super(message);
        this.code = code;
    }

    public Code code() {
        return code;
    }
}
