package yb.mod.media;

import java.nio.charset.StandardCharsets;
import java.util.Optional;
import java.util.Set;

/**
 * Bestimmt den Container einer Datei an den ersten Bytes (nie am Content-Type oder Dateinamen des Clients) und
 * prüft, ob er zur gewünschten Art passt. Liefert den MIME-Typ, den die Auslieferung später setzt.
 */
final class MagicBytes {

    /** So viele Bytes genügen für alle Erkennungen. */
    static final int HEAD = 64;

    private static final Set<String> VIDEO_BRANDS = Set.of("isom", "iso2", "mp41", "mp42", "avc1", "M4V ", "qt  ");

    private MagicBytes() {
    }

    /** Leer, wenn der Container unbekannt ist oder nicht zu {@code kind} passt (HEIC und HEIF zählen nie). */
    static Optional<String> detect(String kind, byte[] head) {
        return switch (kind) {
            case "photo" -> photo(head);
            case "audio" -> audio(head);
            case "video" -> video(head);
            default -> Optional.empty();
        };
    }

    private static Optional<String> photo(byte[] h) {
        if (starts(h, 0xFF, 0xD8, 0xFF)) {
            return Optional.of("image/jpeg");
        }
        if (starts(h, 0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)) {
            return Optional.of("image/png");
        }
        if (h.length >= 12 && ascii(h, 0, "RIFF") && ascii(h, 8, "WEBP")) {
            return Optional.of("image/webp");
        }
        // HEIC/HEIF (ftyp mit heic, heix, hevc, heim, heis, mif1, msf1) ist absichtlich nicht dabei: 415.
        return Optional.empty();
    }

    private static Optional<String> audio(byte[] h) {
        if (ascii(h, 0, "ID3") || (h.length >= 2 && (h[0] & 0xFF) == 0xFF && (h[1] & 0xE0) == 0xE0)) {
            return Optional.of("audio/mpeg");
        }
        if (ascii(h, 0, "OggS")) {
            return Optional.of("audio/ogg");
        }
        if (isFtyp(h) && "M4A ".equals(brand(h))) {
            return Optional.of("audio/mp4");
        }
        if (starts(h, 0x1A, 0x45, 0xDF, 0xA3)) {
            return Optional.of("audio/webm");
        }
        return Optional.empty();
    }

    private static Optional<String> video(byte[] h) {
        if (isFtyp(h)) {
            String brand = brand(h);
            if ("qt  ".equals(brand)) {
                return Optional.of("video/quicktime");
            }
            if (VIDEO_BRANDS.contains(brand)) {
                return Optional.of("video/mp4");
            }
            return Optional.empty();
        }
        if (starts(h, 0x1A, 0x45, 0xDF, 0xA3)) {
            return Optional.of("video/webm");
        }
        return Optional.empty();
    }

    private static boolean isFtyp(byte[] h) {
        return h.length >= 12 && ascii(h, 4, "ftyp");
    }

    private static String brand(byte[] h) {
        return new String(h, 8, 4, StandardCharsets.ISO_8859_1);
    }

    private static boolean starts(byte[] h, int... prefix) {
        if (h.length < prefix.length) {
            return false;
        }
        for (int i = 0; i < prefix.length; i++) {
            if ((h[i] & 0xFF) != prefix[i]) {
                return false;
            }
        }
        return true;
    }

    private static boolean ascii(byte[] h, int off, String s) {
        if (h.length < off + s.length()) {
            return false;
        }
        for (int i = 0; i < s.length(); i++) {
            if (h[off + i] != (byte) s.charAt(i)) {
                return false;
            }
        }
        return true;
    }
}
