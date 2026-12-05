package yb.mod.auth;

/** Models der Templates. */
public final class AuthViews {

    private AuthViews() {
    }

    /** {@code setup} ist der Setup-Token aus der URL oder null. */
    public record Register(String setup) {
    }

    public record Verify(String token) {
    }

    /** Formular von {@code /device/confirm}: das Token aus dem Link. */
    public record DeviceConfirm(String token) {
    }

    /** Eine Meldung: Titel- und Text-Key, optional die Element-Id des Textes (Default {@code auth-message}). */
    public record Message(String titleKey, String textKey, String id) {

        public Message(String titleKey, String textKey) {
            this(titleKey, textKey, "auth-message");
        }
    }

    /** Formular von {@code /reset/confirm}: das Token aus dem Link. */
    public record ResetConfirm(String token) {
    }

    /** Ein Gerät auf {@code /account}. {@code lastSeen} ist ein ISO-Zeitpunkt. */
    public record Device(String id, String label, String lastSeen, boolean current) {
    }

    /** Die Konto-Seite. {@code owner}: zeigt das Admin-Formular. */
    public record Account(String handle, java.util.List<Device> devices, boolean owner) {
    }
}
