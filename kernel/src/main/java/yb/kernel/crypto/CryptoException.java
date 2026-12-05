package yb.kernel.crypto;

/** Ver- oder Entschlüsselung gescheitert. Die Meldung enthält nie Key-Material oder Klartext. */
public final class CryptoException extends RuntimeException {

    public CryptoException(String message) {
        super(message);
    }

    public CryptoException(String message, Throwable cause) {
        super(message, cause);
    }
}
