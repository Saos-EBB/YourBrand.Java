package yb.mod.auth;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;

import java.time.Duration;
import java.util.concurrent.atomic.AtomicInteger;

/** Festes Fenster pro Schlüssel (pro JVM): Das Fenster beginnt beim ersten Versuch, jeder Versuch zählt. */
final class Limiter {

    private final Cache<String, AtomicInteger> counts;
    private final int max;

    Limiter(int max, Duration window) {
        this.max = max;
        this.counts = Caffeine.newBuilder().expireAfterWrite(window).maximumSize(100_000).build();
    }

    /**
     * Schlüssel für eine Client-IP: IPv4 unverändert, IPv6 auf das /64-Präfix (ein Anschluss hat meist ein ganzes /64,
     * sonst umgeht man das Limit mit einer anderen Adresse aus demselben Netz). Kein DNS, nur Literale.
     */
    static String ipKey(String ip) {
        if (ip == null || ip.indexOf(':') < 0) {
            return ip;
        }
        try {
            byte[] b = java.net.InetAddress.getByName(ip).getAddress();
            if (b.length != 16) {
                return ip;
            }
            return java.util.HexFormat.of().formatHex(b, 0, 8) + "::/64";
        } catch (java.net.UnknownHostException | RuntimeException e) {
            return ip;
        }
    }

    /** Zählt einen Versuch, ohne ihn zu prüfen (für Limits, die nur Fehlschläge zählen). */
    void hit(String key) {
        counts.get(key, k -> new AtomicInteger()).incrementAndGet();
    }

    /** Nimmt einen mit {@link #tryAcquire} gezählten Versuch zurück (z. B. weil er doch kein Fehlschlag war). */
    void release(String key) {
        AtomicInteger n = counts.getIfPresent(key);
        if (n != null) {
            n.updateAndGet(v -> Math.max(0, v - 1));
        }
    }

    /** Zählt den Versuch und sagt, ob er noch erlaubt ist. */
    boolean tryAcquire(String key) {
        return counts.get(key, k -> new AtomicInteger()).incrementAndGet() <= max;
    }
}
