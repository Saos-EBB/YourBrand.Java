package yb.kernel.db;

/** Fehler beim Migrieren oder bei einem DB-Zugriff. Ungeprüft, damit Module keine SQLException durchreichen müssen. */
public class DbException extends RuntimeException {

    public DbException(String message) {
        super(message);
    }

    public DbException(String message, Throwable cause) {
        super(message, cause);
    }
}
