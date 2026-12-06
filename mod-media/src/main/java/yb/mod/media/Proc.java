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
 */
final class Proc {

    static final int MAX_OUTPUT = 64 * 1024;

    /** Das Programm ist gescheitert (Exit ungleich 0, Zeitlimit, nicht startbar). {@code code} enthält nie Inhalt. */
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

    /** Ein Platz der Semaphore, gehalten für einen ganzen Job. */
    @FunctionalInterface
    interface Permit extends AutoCloseable {
        @Override
        void close();
    }

    private final int timeoutSeconds;
    private final Semaphore permits;
    private int counter;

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

    /** Führt das Programm aus und gibt stdout zurück (höchstens 64 KiB). */
    String run(Path workDir, List<String> argv) throws ProcFailed {
        int n;
        synchronized (this) {
            n = counter++;
        }
        Path out = workDir.resolve("stdout-" + n + ".txt");
        Path err = workDir.resolve("stderr-" + n + ".txt");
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
            throw new ProcFailed("start");
        }
        try {
            if (!p.waitFor(timeoutSeconds, TimeUnit.SECONDS)) {
                kill(p);
                throw new ProcFailed("timeout");
            }
        } catch (InterruptedException e) {
            kill(p);
            Thread.currentThread().interrupt();
            throw new IllegalStateException("media: unterbrochen");
        }
        if (p.exitValue() != 0) {
            throw new ProcFailed("exit");
        }
        try (InputStream in = Files.newInputStream(out)) {
            return new String(in.readNBytes(MAX_OUTPUT), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new ProcFailed("output");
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
