package yb.mod.auth;

import com.password4j.Argon2Function;
import com.password4j.Password;
import com.password4j.types.Argon2;
import yb.kernel.http.ApiError;

import java.nio.charset.StandardCharsets;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;

/** Argon2id über Password4j. Jeder Hash belegt {@code memoryKiB}, deshalb begrenzt eine Semaphore die Parallelität. */
final class Passwords {

    private static final long WAIT_MS = 250;

    /** Zählt jeden Argon2-Hash (für Tests: Neu und Duplikat rechnen je genau einmal). */
    static final java.util.concurrent.atomic.AtomicLong HASH_CALLS = new java.util.concurrent.atomic.AtomicLong();
    /** Nur Tests: läuft nach dem Zähler im Hash, mit gehaltener Semaphore. */
    static volatile Runnable hashHook;

    private final Argon2Function fn;
    private final Semaphore permits;

    Passwords(AuthConfig cfg) {
        this.fn = Argon2Function.getInstance(cfg.memoryKiB(), cfg.iterations(), cfg.parallelism(), 32, Argon2.ID);
        this.permits = new Semaphore(cfg.maxParallelHashes());
    }

    /** Encodierter Hash ({@code $argon2id$v=19$m=…}) als UTF-8-Bytes für {@code bytea}. Voll: 503 {@code http.overloaded}. */
    byte[] hash(String password) {
        acquire();
        try {
            HASH_CALLS.incrementAndGet();
            Runnable hook = hashHook;
            if (hook != null) {
                hook.run();
            }
            return Password.hash(password).addRandomSalt(16).with(fn).getResult().getBytes(StandardCharsets.UTF_8);
        } finally {
            permits.release();
        }
    }

    /**
     * Hash eines festen Textes mit denselben Parametern, ohne Semaphore und Zähler. Gegen ihn prüft der Login, wenn der
     * User unbekannt ist: gleiche Rechenzeit wie bei einem echten Hash.
     */
    byte[] dummyHash() {
        return Password.hash("dummy-password-for-unknown-users").addRandomSalt(16).with(fn).getResult()
                .getBytes(StandardCharsets.UTF_8);
    }

    /** Prüft gegen einen Hash aus {@link #hash} (Login). Gleiche Semaphore. */
    boolean verify(String password, byte[] stored) {
        acquire();
        try {
            return Password.check(password, new String(stored, StandardCharsets.UTF_8)).with(fn);
        } finally {
            permits.release();
        }
    }

    private void acquire() {
        try {
            if (!permits.tryAcquire(WAIT_MS, TimeUnit.MILLISECONDS)) {
                throw new ApiError(503, "http.overloaded");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new ApiError(503, "http.overloaded");
        }
    }
}
