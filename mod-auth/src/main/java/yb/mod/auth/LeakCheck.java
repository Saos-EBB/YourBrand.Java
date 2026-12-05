package yb.mod.auth;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.HexFormat;

/**
 * Passwort-Leak-Prüfung per k-Anonymity (HIBP-Range-API): Nur die ersten 5 Hex-Zeichen von SHA-1 verlassen den
 * Server. Fällt die Prüfung aus (Netz, Timeout, Nicht-200), geht die Registrierung durch (fail-open, WARN ohne Passwort).
 */
final class LeakCheck {

    private static final Logger LOG = LoggerFactory.getLogger(LeakCheck.class);
    private static final Duration TIMEOUT = Duration.ofSeconds(2);
    private static final int MAX_BODY = 4 << 20;

    private final boolean enabled;
    private final String baseUrl;
    private final HttpClient client = HttpClient.newBuilder().connectTimeout(TIMEOUT)
            .followRedirects(HttpClient.Redirect.NEVER).build();

    LeakCheck(boolean enabled, String baseUrl) {
        this.enabled = enabled;
        this.baseUrl = baseUrl;
    }

    /** {@code true}, wenn das Passwort in einem bekannten Leak steht. */
    boolean isPwned(String password) {
        if (!enabled) {
            return false;
        }
        String sha1;
        try {
            sha1 = HexFormat.of().withUpperCase().formatHex(
                    MessageDigest.getInstance("SHA-1").digest(password.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
        String prefix = sha1.substring(0, 5);
        String suffix = sha1.substring(5);
        try {
            HttpRequest req = HttpRequest.newBuilder(URI.create(baseUrl + prefix)).timeout(TIMEOUT)
                    .header("Add-Padding", "true").GET().build();
            HttpResponse<InputStream> res = client.send(req, HttpResponse.BodyHandlers.ofInputStream());
            try (InputStream in = res.body()) {
                if (res.statusCode() != 200) {
                    LOG.warn("Leak-Prüfung übersprungen: Status {}", res.statusCode());
                    return false;
                }
                String body = new String(in.readNBytes(MAX_BODY), StandardCharsets.UTF_8);
                for (String line : body.split("\r?\n")) {
                    int colon = line.indexOf(':');
                    if (colon != 35 || !line.regionMatches(true, 0, suffix, 0, 35)) {
                        continue;
                    }
                    try {
                        if (Long.parseLong(line.substring(colon + 1).strip()) > 0) {
                            return true;
                        }
                    } catch (NumberFormatException ignored) {
                        // kaputte Zeile: ignorieren
                    }
                }
                return false;
            }
        } catch (IOException | RuntimeException e) {
            LOG.warn("Leak-Prüfung übersprungen: {}", e.getClass().getSimpleName());
            return false;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            LOG.warn("Leak-Prüfung übersprungen: unterbrochen");
            return false;
        }
    }
}
