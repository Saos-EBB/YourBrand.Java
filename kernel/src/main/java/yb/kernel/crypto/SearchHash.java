package yb.kernel.crypto;

import javax.crypto.Mac;
import javax.crypto.SecretKey;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.util.Objects;

/**
 * Deterministischer Hash für Suchfelder: HMAC-SHA256 mit eigenem Key ({@code YB_SEARCH_KEY}). Damit lässt sich
 * nach einem verschlüsselten Feld suchen, ohne den Klartext zu indizieren.
 */
public final class SearchHash {

    private static final String MAC = "HmacSHA256";

    private final SecretKey key;

    SearchHash(SecretKey key) {
        this.key = key;
    }

    /**
     * HMAC-SHA256 über {@code context} und {@code normalizedValue}, 32 Bytes für {@code bytea}. Der {@code context}
     * (z. B. {@code "auth.user.email"}) geht mit in den Hash, gleiche Werte in verschiedenen Feldern sehen also
     * verschieden aus.
     * <p>
     * <b>Normalisieren muss der Aufrufer</b>, und zwar beim Schreiben und beim Suchen gleich: z. B. E-Mail
     * {@code strip().toLowerCase(Locale.ROOT)}, Telefonnummer nur Ziffern. Sonst findet die Suche nichts.
     */
    public byte[] hash(String context, String normalizedValue) {
        Objects.requireNonNull(normalizedValue, "normalizedValue");
        if (context == null || context.isBlank()) {
            throw new IllegalArgumentException("context ist Pflicht, z. B. \"auth.user.email\"");
        }
        byte[] ctx = context.getBytes(StandardCharsets.UTF_8);
        byte[] value = normalizedValue.getBytes(StandardCharsets.UTF_8);
        try {
            Mac mac = Mac.getInstance(MAC);
            mac.init(key);
            // Länge vor dem context: "a" + "bc" und "ab" + "c" ergeben so verschiedene Eingaben.
            mac.update(ByteBuffer.allocate(4).putInt(ctx.length).array());
            mac.update(ctx);
            return mac.doFinal(value);
        } catch (GeneralSecurityException e) {
            throw new CryptoException("SearchHash fehlgeschlagen (" + e.getClass().getSimpleName() + ")");
        }
    }

    /** Nie Key-Material. */
    @Override
    public String toString() {
        return "SearchHash[HmacSHA256]";
    }
}
