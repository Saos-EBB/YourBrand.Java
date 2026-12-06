package yb.mod.chat;

import java.security.SecureRandom;
import java.time.Instant;
import java.util.UUID;

/**
 * UUIDv7 in Java: 48 Bit Millisekunden, Version 7, 12 Bit Zähler (rand_a), 62 Bit Zufall. Innerhalb einer JVM streng
 * monoton: Im selben Millisekunde zählt der Zähler hoch, läuft er über oder geht die Uhr zurück, wird die letzte
 * Millisekunde um 1 erhöht. Die Id steht vor dem INSERT fest (sie ist Teil der AAD des Textes). Keyset-Pagination
 * ({@code id < before}) braucht diese Ordnung.
 */
final class Uuid7 {

    private static final SecureRandom RANDOM = new SecureRandom();

    private static long lastMs = 0;
    private static int lastSeq = 0;

    private Uuid7() {
    }

    static UUID next() {
        long ms;
        int seq;
        synchronized (Uuid7.class) {
            long now = System.currentTimeMillis();
            if (now > lastMs) {
                lastMs = now;
                lastSeq = RANDOM.nextInt(1 << 10);   // Platz für Zähler im selben ms lassen
            } else {
                lastSeq++;
                if (lastSeq > 0xFFF) {
                    lastMs++;
                    lastSeq = 0;
                }
            }
            ms = lastMs;
            seq = lastSeq;
        }
        long msb = (ms << 16) | 0x7000L | seq;
        long lsb = (RANDOM.nextLong() & 0x3FFFFFFFFFFFFFFFL) | 0x8000000000000000L;
        return new UUID(msb, lsb);
    }

    /** Der Zeitstempel einer v7-Id. */
    static Instant instant(UUID id) {
        return Instant.ofEpochMilli(id.getMostSignificantBits() >>> 16);
    }
}
