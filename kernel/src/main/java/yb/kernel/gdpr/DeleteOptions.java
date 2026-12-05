package yb.kernel.gdpr;

/**
 * Optionen der Löschung. {@code deleteOwnContent}: auch Inhalte löschen, die der User für andere geschrieben hat
 * (z. B. eigene Chat-Nachrichten). Sonst nur anonymisieren, was das Modul dafür vorsieht.
 */
public record DeleteOptions(boolean deleteOwnContent) {

    /** {@code deleteOwnContent = true}. */
    public static DeleteOptions defaults() {
        return new DeleteOptions(true);
    }
}
