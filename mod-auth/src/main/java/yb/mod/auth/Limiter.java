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

    /** Zählt den Versuch und sagt, ob er noch erlaubt ist. */
    boolean tryAcquire(String key) {
        return counts.get(key, k -> new AtomicInteger()).incrementAndGet() <= max;
    }
}
