package yb.kernel.db;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.util.HexFormat;
import java.util.regex.Pattern;

/**
 * DB-Passwort einer Modul-Rolle: HMAC-SHA256 über {@code "yb-db-module:" + modul}, Key ist
 * {@code YB_DB_MODULE_SECRET}, als Hex in Kleinbuchstaben. Hex, weil das Passwort im
 * {@code ALTER ROLE} als Literal steht (keine Bind-Parameter). Taucht nie in Logs oder Meldungen auf.
 */
public final class ModulePasswords {

    static final Pattern FORMAT = Pattern.compile("^[0-9a-f]{64}$");

    private ModulePasswords() {
    }

    public static String of(String secret, String module) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            return HexFormat.of().formatHex(mac.doFinal(("yb-db-module:" + module).getBytes(StandardCharsets.UTF_8)));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("HmacSHA256 nicht verfügbar", e);
        }
    }
}
