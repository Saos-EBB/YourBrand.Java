package yb.mod.auth;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.Base64;

/** Zufallstokens: 32 Bytes, Base64url ohne Padding. In der DB steht nur SHA-256 der 32 Rohbytes. */
final class Tokens {

    private static final SecureRandom RANDOM = new SecureRandom();

    private Tokens() {
    }

    static String generate() {
        byte[] b = new byte[32];
        RANDOM.nextBytes(b);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(b);
    }

    /** Hat der Text die Form, die {@link #generate()} liefert? Spart die DB-Abfrage bei Müll im Cookie. */
    static boolean wellFormed(String token) {
        if (token == null || token.length() != 43) {
            return false;
        }
        try {
            byte[] raw = Base64.getUrlDecoder().decode(token);
            return raw.length == 32 && Base64.getUrlEncoder().withoutPadding().encodeToString(raw).equals(token);
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    /**
     * SHA-256 der dekodierten 32 Bytes. Ist der Text kein gültiges Token (kein Base64url, falsche Länge), kommt ein
     * Hash mit Präfix zurück, der zu keinem gespeicherten Token passen kann. Der Aufrufer behandelt das wie ein
     * unbekanntes Token, ohne eigenen Fehlerpfad.
     */
    static byte[] hash(String token) {
        byte[] raw;
        try {
            raw = Base64.getUrlDecoder().decode(token);
        } catch (IllegalArgumentException e) {
            raw = null;
        }
        // Kanonisch: nur die Form, die generate() liefert (Base64url ohne Padding, keine abweichenden Endbits).
        if (raw == null || raw.length != 32
                || !Base64.getUrlEncoder().withoutPadding().encodeToString(raw).equals(token)) {
            raw = ("invalid:" + token).getBytes(StandardCharsets.UTF_8);
        }
        try {
            return MessageDigest.getInstance("SHA-256").digest(raw);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
