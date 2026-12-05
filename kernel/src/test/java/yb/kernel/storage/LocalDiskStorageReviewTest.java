package yb.kernel.storage;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import yb.kernel.http.ApiError;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/** Ergänzungen aus dem Review: Größenarithmetik, Fehlerarten bei get, Rechte, Randfälle der Pfade. */
class LocalDiskStorageReviewTest {

    private static final String CT = "application/octet-stream";

    @TempDir
    Path tmp;
    Path root;
    LocalDiskStorage storage;

    @BeforeEach
    void setUp() {
        root = tmp.resolve("data").resolve("slug");
        storage = new LocalDiskStorage(root, "demo");
    }

    private void put(String key, String data) {
        byte[] b = data.getBytes(StandardCharsets.UTF_8);
        storage.put(key, new ByteArrayInputStream(b), b.length, CT);
    }

    private static List<Path> files(Path dir) throws IOException {
        try (Stream<Path> s = Files.walk(dir)) {
            return s.filter(p -> !Files.isDirectory(p, java.nio.file.LinkOption.NOFOLLOW_LINKS)).toList();
        }
    }

    @Test
    void sizeLongMaxValueWithShortStreamIsSizeMismatch() throws IOException {
        ApiError e = assertThrows(ApiError.class,
                () -> storage.put("demo/f", new ByteArrayInputStream(new byte[]{1, 2, 3}), Long.MAX_VALUE, CT));
        assertEquals(400, e.status());
        assertEquals("storage.size_mismatch", e.code());
        assertFalse(storage.exists("demo/f"));
        assertTrue(files(root).isEmpty(), files(root).toString());
    }

    @Test
    void zeroByteReadIsAnErrorNotAnEndlessLoop() throws IOException {
        InputStream zero = new InputStream() {
            @Override
            public int read() {
                return 0;
            }

            @Override
            public int read(byte[] b, int off, int len) {
                return 0;
            }
        };
        assertThrows(UncheckedIOException.class, () -> storage.put("demo/f", zero, 10, CT));
        assertTrue(files(root).isEmpty());
    }

    @Test
    void getWithoutReadPermissionIsNotA404() throws IOException {
        put("demo/secret", "x");
        Path file = root.resolve("demo/secret");
        Files.setPosixFilePermissions(file, Set.<PosixFilePermission>of());
        try {
            assumeTrue(!Files.isReadable(file), "läuft als root, chmod 000 hilft nicht");
            assertThrows(UncheckedIOException.class, () -> storage.get("demo/secret"));
        } finally {
            Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rw-------"));
        }
    }

    @Test
    void dotAndTempSegmentsAreRejected() {
        for (String key : List.of("demo/.", "demo/a/./b", "demo/./a", "demo/.tmp-x", "demo/a/.tmp-x/b")) {
            assertThrows(IllegalArgumentException.class, () -> put(key, "x"), key);
            assertThrows(IllegalArgumentException.class, () -> storage.exists(key), key);
        }
    }

    @Test
    void freshRootAndSubdirectoriesAre0700() throws IOException {
        put("demo/a/b/c", "x");
        for (Path p : List.of(root, tmp.resolve("data"), root.resolve("demo"), root.resolve("demo/a"),
                root.resolve("demo/a/b"))) {
            assertEquals("rwx------", PosixFilePermissions.toString(Files.getPosixFilePermissions(p)), p.toString());
        }
    }

    @Test
    void rootThatIsASymlinkIsResolvedOnce() throws IOException {
        Path real = Files.createDirectories(tmp.resolve("real"));
        Path link = tmp.resolve("rootlink");
        Files.createSymbolicLink(link, real);
        LocalDiskStorage s = new LocalDiskStorage(link, "demo");
        s.put("demo/f", new ByteArrayInputStream("hi".getBytes()), 2, CT);
        assertTrue(Files.exists(real.resolve("demo/f")));
        assertTrue(s.exists("demo/f"));
        assertThrows(IllegalArgumentException.class, () -> s.exists("demo/../../x"));
        assertThrows(IllegalArgumentException.class, () -> s.get("../real/demo/f"));
    }

    @Test
    void putOntoExistingDirectoryFails() throws IOException {
        put("demo/a/b", "x");
        assertThrows(IllegalArgumentException.class, () -> put("demo/a", "y"));
        assertTrue(storage.exists("demo/a/b"));
        assertTrue(files(root).stream().noneMatch(p -> p.getFileName().toString().startsWith(".tmp-")));
    }

    @Test
    void putBelowAFileFailsWithoutLeftovers() throws IOException {
        put("demo/a", "datei");
        assertThrows(RuntimeException.class, () -> put("demo/a/b", "x"));
        assertEquals(List.of(root.resolve("demo/a")), files(root));
        assertEquals("datei", Files.readString(root.resolve("demo/a")));
    }

    @Test
    void concurrentPutsLeaveOneCompleteContentAndNoTemp() throws Exception {
        int n = 8;
        String[] contents = new String[n];
        for (int i = 0; i < n; i++) {
            contents[i] = String.valueOf(i).repeat(200_000);
        }
        CountDownLatch go = new CountDownLatch(1);
        try (ExecutorService pool = Executors.newFixedThreadPool(n)) {
            List<Future<?>> fs = new ArrayList<>();
            for (int i = 0; i < n; i++) {
                String c = contents[i];
                fs.add(pool.submit(() -> {
                    go.await();
                    put("demo/same", c);
                    return null;
                }));
            }
            go.countDown();
            for (Future<?> f : fs) {
                f.get();
            }
        }
        byte[] got;
        try (InputStream in = storage.get("demo/same")) {
            got = in.readAllBytes();
        }
        boolean matches = false;
        for (String c : contents) {
            matches |= Arrays.equals(got, c.getBytes(StandardCharsets.UTF_8));
        }
        assertTrue(matches, "Inhalt ist keiner der geschriebenen");
        assertEquals(List.of(root.resolve("demo/same")), files(root));
    }

    @Test
    void storageOfModuleRejectsOtherModuleKeys() {
        LocalDiskStorage a = new LocalDiskStorage(root, "a");
        assertThrows(IllegalArgumentException.class, () -> a.put("b/x", new ByteArrayInputStream(new byte[1]), 1, CT));
        assertThrows(IllegalArgumentException.class, () -> a.get("b/x"));
        assertThrows(IllegalArgumentException.class, () -> a.exists("b/x"));
        assertThrows(IllegalArgumentException.class, () -> a.delete("b/x"));
    }
}
