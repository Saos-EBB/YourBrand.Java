package yb.mod.media;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;

/**
 * Startet externe Programme (vips, ffmpeg, ffprobe) auf nicht vertrauenswürdigen Dateien: Argumentliste ohne Shell,
 * stdin geschlossen, stdout und stderr in Dateien des Arbeitsordners (höchstens 64 KiB werden gelesen), Zeitlimit mit
 * {@code destroyForcibly} auch für Kindprozesse, leere Umgebung (keine Secrets des Kernels im Kindprozess).
 * Argumente sind nur Konstanten, Zahlen aus der Config und absolute Pfade im Arbeitsordner.
 *
 * <p>Zwei Arten von Fehlern: {@link ProcFailed} heißt, die Eingabe ist schuld (sauberes Exit ungleich 0, Zeitlimit):
 * Die Datei wird abgelehnt. {@link ProcInfraException} heißt, die Umgebung ist schuld (Programm nicht startbar oder
 * fehlt, durch ein Signal beendet, z. B. OOM-Killer): Der Job wirft und wird wiederholt.
 */
class Proc {

    static final int MAX_OUTPUT = 64 * 1024;
    /** Ein Prozess, der mit Exit 129..159 endet, wurde von einem Signal (1..31) beendet, nicht von sich selbst. */
    private static final int SIGNAL_MIN = 129;
    private static final int SIGNAL_MAX = 159;

    /** Die Eingabe ist schuld (Exit ungleich 0, Zeitlimit). {@code code} enthält nie Inhalt. */
    static final class ProcFailed extends Exception {
        private final String code;

        ProcFailed(String code) {
            super(code);
            this.code = code;
        }

        String code() {
            return code;
        }
    }

    /** Die Umgebung ist schuld (nicht startbar, Signal): Retry, nicht ablehnen. */
    static final class ProcInfraException extends RuntimeException {
        ProcInfraException(String message) {
            super(message);
        }
    }

    /** Erzeugt den {@link Proc} aus der Config (Tests setzen eine Attrappe ein). */
    @FunctionalInterface
    interface ProcFactory {
        Proc create(MediaConfig cfg);
    }

    /** Ein Platz der Semaphore, gehalten für einen ganzen Job. */
    @FunctionalInterface
    interface Permit extends AutoCloseable {
        @Override
        void close();
    }

    /** Arbeitsordner und Gesamtfrist eines Jobs. */
    final class Scope {
        private final Path workDir;
        private final long deadline;

        private Scope(Path workDir, long deadline) {
            this.workDir = workDir;
            this.deadline = deadline;
        }

        Path workDir() {
            return workDir;
        }

        String run(List<String> argv) throws ProcFailed {
            return Proc.this.run(workDir, argv, deadline);
        }
    }

    private final int timeoutSeconds;
    private final Semaphore permits;

    Proc(int timeoutSeconds, int maxParallel) {
        this.timeoutSeconds = timeoutSeconds;
        this.permits = new Semaphore(maxParallel, true);
    }

    Permit acquire() {
        try {
            permits.acquire();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("media: unterbrochen beim Warten auf einen Transcode-Platz");
        }
        return permits::release;
    }

    /** Ein Job: alle Aufrufe zusammen haben höchstens {@code 3 × processTimeoutSeconds}. */
    Scope scope(Path workDir) {
        return new Scope(workDir, System.nanoTime() + TimeUnit.SECONDS.toNanos(3L * timeoutSeconds));
    }

    /** Ein einzelner Aufruf mit dem Zeitlimit pro Aufruf (ohne Gesamtfrist). */
    String run(Path workDir, List<String> argv) throws ProcFailed {
        return run(workDir, argv, System.nanoTime() + TimeUnit.SECONDS.toNanos(timeoutSeconds));
    }

    /** Überschreibbar für Tests (Fehler einschleusen). */
    String run(Path workDir, List<String> argv, long deadline) throws ProcFailed {
        long remaining = deadline - System.nanoTime();
        if (remaining <= 0) {
            throw new ProcFailed("deadline");
        }
        long limit = Math.min(remaining, TimeUnit.SECONDS.toNanos(timeoutSeconds));
        Path out;
        Path err;
        try {
            out = Files.createTempFile(workDir, "stdout-", ".txt");
            err = Files.createTempFile(workDir, "stderr-", ".txt");
        } catch (IOException e) {
            throw new ProcInfraException("media: Arbeitsordner nicht beschreibbar");
        }
        ProcessBuilder pb = new ProcessBuilder(argv);
        pb.directory(workDir.toFile());
        pb.redirectInput(ProcessBuilder.Redirect.from(new File("/dev/null")));
        pb.redirectOutput(out.toFile());
        pb.redirectError(err.toFile());
        Map<String, String> env = pb.environment();
        String path = env.get("PATH");
        env.clear();
        env.put("PATH", path == null ? "/usr/local/bin:/usr/bin:/bin" : path);
        env.put("LANG", "C");
        env.put("HOME", workDir.toString());
        env.put("VIPS_CONCURRENCY", "2");
        env.put("VIPS_BLOCK_UNTRUSTED", "1");
        Process p;
        try {
            p = pb.start();
        } catch (IOException e) {
            // Programm fehlt oder ist nicht ausführbar: kein Fehler der Datei.
            throw new ProcInfraException("media: Programm " + argv.get(0) + " nicht startbar");
        }
        try {
            if (!p.waitFor(limit, TimeUnit.NANOSECONDS)) {
                kill(p);
                throw new ProcFailed("timeout");
            }
        } catch (InterruptedException e) {
            kill(p);
            Thread.currentThread().interrupt();
            throw new IllegalStateException("media: unterbrochen");
        }
        int exit = p.exitValue();
        if (exit >= SIGNAL_MIN && exit <= SIGNAL_MAX) {
            throw new ProcInfraException("media: " + argv.get(0) + " wurde durch ein Signal beendet (Exit " + exit + ")");
        }
        if (exit != 0) {
            throw new ProcFailed("exit");
        }
        try (InputStream in = Files.newInputStream(out)) {
            return new String(in.readNBytes(MAX_OUTPUT), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new ProcInfraException("media: Ausgabe nicht lesbar");
        }
    }

    private static void kill(Process p) {
        // Erst die Kinder, dann der Prozess selbst.
        p.descendants().forEach(ProcessHandle::destroyForcibly);
        p.destroyForcibly();
        try {
            p.waitFor(5, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
