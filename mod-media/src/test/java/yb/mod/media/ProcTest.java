package yb.mod.media;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Fehlerarten von {@link Proc}: Eingabe schuld (ProcFailed) oder Umgebung schuld (Retry). */
class ProcTest {

    @TempDir
    Path dir;

    @Test
    void missingToolIsAnInfrastructureError() {
        Proc p = new Proc(5, 1);
        assertThrows(Proc.ProcInfraException.class, () -> p.run(dir, List.of("/nonexistent/yb-tool", "x")));
    }

    @Test
    void killedBySignalIsAnInfrastructureError() {
        Proc p = new Proc(5, 1);
        assertThrows(Proc.ProcInfraException.class, () -> p.run(dir, List.of("sh", "-c", "kill -9 $$")));
    }

    @Test
    void cleanNonZeroExitIsTheInputsFault() {
        Proc p = new Proc(5, 1);
        Proc.ProcFailed e = assertThrows(Proc.ProcFailed.class, () -> p.run(dir, List.of("sh", "-c", "exit 3")));
        assertEquals("exit", e.code());
    }

    @Test
    void timeoutKillsTheProcessAndItsChildren() throws Exception {
        Proc p = new Proc(1, 1);
        Path marker = dir.resolve("child.pid");
        Proc.ProcFailed e = assertThrows(Proc.ProcFailed.class, () -> p.run(dir,
                List.of("sh", "-c", "sleep 30 & echo $! > " + marker + "; wait")));
        assertEquals("timeout", e.code());
        long pid = Long.parseLong(Files.readString(marker).strip());
        long end = System.nanoTime() + 5_000_000_000L;
        while (ProcessHandle.of(pid).map(ProcessHandle::isAlive).orElse(false) && System.nanoTime() < end) {
            Thread.sleep(50);
        }
        assertTrue(ProcessHandle.of(pid).map(h -> !h.isAlive()).orElse(true), "Kindprozess läuft noch");
    }

    @Test
    void outputIsBoundedAndEnvironmentIsEmpty() throws Exception {
        Proc p = new Proc(5, 1);
        String out = p.run(dir, List.of("sh", "-c", "head -c 200000 /dev/zero | tr '\\0' a"));
        assertEquals(Proc.MAX_OUTPUT, out.length());
        String env = p.run(dir, List.of("sh", "-c", "env"));
        assertFalse(env.contains("YB_"), env);
    }

    @Test
    void jobDeadlineStopsFurtherCalls() {
        Proc p = new Proc(1, 1);
        Proc.Scope scope = p.scope(dir);
        for (int i = 0; i < 3; i++) {
            assertThrows(Proc.ProcFailed.class, () -> scope.run(List.of("sleep", "5")));
        }
        Proc.ProcFailed e = assertThrows(Proc.ProcFailed.class, () -> scope.run(List.of("true")));
        assertEquals("deadline", e.code());
    }
}
