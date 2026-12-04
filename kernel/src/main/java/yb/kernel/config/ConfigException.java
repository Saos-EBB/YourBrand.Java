package yb.kernel.config;

/** Ungültige oder nicht lesbare tenant.json. Die Meldung nennt Feld und Grund. */
public class ConfigException extends RuntimeException {

    public ConfigException(String message) {
        super(message);
    }
}
