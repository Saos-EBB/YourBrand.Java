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

    /** Eine Meldung: Titel- und Text-Key. */
    public record Message(String titleKey, String textKey) {
    }
}
