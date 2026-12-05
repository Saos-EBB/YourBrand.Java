package yb.kernel.storage;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import yb.kernel.http.ApiError;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Lokaler Speicher auf einem Temp-Verzeichnis, ohne DB. */
class LocalDiskStorageTest {

    private static final String CT = "application/octet-stream";

    @TempDir
    Path tmp;
    Path root;
    Path outside;
    LocalDiskStorage storage;

    @BeforeEach
    void setUp() throws IOException {
        root = tmp.resolve("root");
        outside = tmp.resolve("outside");
        Files.createDirectories(outside);
        storage = new LocalDiskStorage(root, "demo");
    }

    private static byte[] b(String s) {
        return s.getBytes(StandardCharsets.UTF_8);
    }

    private void put(String key, byte[] data) {
        storage.put(key, new ByteArrayInputStream(data), data.length, CT);
    }

    private byte[] read(String key) throws IOException {
        try (InputStream in = storage.get(key)) {
            return in.readAllBytes();
        }
    }

    /** Alle regulären Dateien (und Symlinks) unter dem Verzeichnis, Verzeichnisse dürfen bleiben. */
    private static List<Path> files(Path dir) throws IOException {
        try (Stream<Path> s = Files.walk(dir)) {
            return s.filter(p -> !Files.isDirectory(p, java.nio.file.LinkOption.NOFOLLOW_LINKS)).toList();
        }
    }

    /** Ein Stream, der nach {@code good} Bytes eine IOException wirft. */
    private static InputStream failingAfter(byte[] good) {
        return new InputStream() {
            int pos = 0;

            @Override
            public int read() throws IOException {
                if (pos >= good.length) {
                    throw new IOException("kaputt");
                }
                return good[pos++] & 0xff;
            }

            @Override
            public int read(byte[] buf, int off, int len) throws IOException {
                if (pos >= good.length) {
                    throw new IOException("kaputt");
                }
                int n = Math.min(len, good.length - pos);
                System.arraycopy(good, pos, buf, off, n);
                pos += n;
                return n;
            }
        };
    }

    @Test
    void roundtrip() throws IOException {
        put("demo/a/b.txt", b("hallo"));
        assertTrue(storage.exists("demo/a/b.txt"));
        assertArrayEquals(b("hallo"), read("demo/a/b.txt"));
    }

    @Test
    void rootWirdAngelegt() {
        assertTrue(Files.isDirectory(root));
    }

    @Test
    void leereDatei() throws IOException {
        put("demo/empty", new byte[0]);
        assertTrue(storage.exists("demo/empty"));
        assertEquals(0, read("demo/empty").length);
    }

    @Test
    void ueberschreibenErsetztInhalt() throws IOException {
        put("demo/f.txt", b("alt alt alt"));
        put("demo/f.txt", b("neu"));
        assertArrayEquals(b("neu"), read("demo/f.txt"));
        assertEquals(1, files(root).size());
    }

    @Test
    void getFehlendGibt404() {
        ApiError e = assertThrows(ApiError.class, () -> storage.get("demo/gibt-es-nicht"));
        assertEquals(404, e.status());
        assertEquals("storage.not_found", e.code());
        assertFalse(storage.exists("demo/gibt-es-nicht"));
    }

    @Test
    void ungueltigeKeysWerdenAbgelehnt() {
        List<String> keys = List.of(
                "demo/../etc/passwd", "../x", "/etc/passwd", "demo//x", "demo/x/", "demo/%2e%2e/x",
                "demo\\x", "demo/a\\..\\b", "other/x", "Demo/x", "demo/", "demo", "demo/a\0b", "",
                "demo/" + "a".repeat(201));
        for (String key : keys) {
            String msg = "Key: " + key.replace("\0", "<NUL>");
            assertThrows(IllegalArgumentException.class, () -> put(key, b("x")), "put " + msg);
            assertThrows(IllegalArgumentException.class, () -> storage.get(key), "get " + msg);
            assertThrows(IllegalArgumentException.class, () -> storage.exists(key), "exists " + msg);
            assertThrows(IllegalArgumentException.class, () -> storage.delete(key), "delete " + msg);
        }
    }

    @Test
    void nullKeyWirdAbgelehnt() {
        assertThrows(RuntimeException.class, () -> storage.exists(null));
    }

    @Test
    void abgelehnterKeySchreibtNichts() throws IOException {
        assertThrows(IllegalArgumentException.class, () -> put("demo/../escape.txt", b("x")));
        assertThrows(IllegalArgumentException.class, () -> put("other/x", b("x")));
        assertTrue(files(root).isEmpty());
        assertTrue(files(outside).isEmpty());
        assertFalse(Files.exists(tmp.resolve("escape.txt")));
    }

    @Test
    void zuVieleBytesAbbruch413() throws IOException {
        ApiError e = assertThrows(ApiError.class,
                () -> storage.put("demo/big", new ByteArrayInputStream(b("0123456789")), 5, CT));
        assertEquals(413, e.status());
        assertEquals("storage.too_large", e.code());
        assertFalse(storage.exists("demo/big"));
        assertTrue(files(root).isEmpty(), "Rest: " + files(root));
    }

    @Test
    void zuWenigBytesAbbruch400() throws IOException {
        ApiError e = assertThrows(ApiError.class,
                () -> storage.put("demo/small", new ByteArrayInputStream(b("123")), 10, CT));
        assertEquals(400, e.status());
        assertEquals("storage.size_mismatch", e.code());
        assertFalse(storage.exists("demo/small"));
        assertTrue(files(root).isEmpty(), "Rest: " + files(root));
    }

    @Test
    void zuGrossLaesstBestehendeDateiUnveraendert() throws IOException {
        put("demo/f", b("alt"));
        assertThrows(ApiError.class, () -> storage.put("demo/f", new ByteArrayInputStream(b("viel zu lang")), 3, CT));
        assertArrayEquals(b("alt"), read("demo/f"));
        assertEquals(1, files(root).size(), "Rest: " + files(root));
    }

    @Test
    void zuKleinLaesstBestehendeDateiUnveraendert() throws IOException {
        put("demo/f", b("alt"));
        assertThrows(ApiError.class, () -> storage.put("demo/f", new ByteArrayInputStream(b("x")), 50, CT));
        assertArrayEquals(b("alt"), read("demo/f"));
        assertEquals(1, files(root).size(), "Rest: " + files(root));
    }

    @Test
    void abbruchDesStreamsHinterlaesstKeineHalbeDatei() throws IOException {
        assertThrows(RuntimeException.class,
                () -> storage.put("demo/half", failingAfter(b("anfang")), 100, CT));
        assertFalse(storage.exists("demo/half"));
        assertTrue(files(root).isEmpty(), "Rest: " + files(root));
    }

    @Test
    void abbruchDesStreamsLaesstBestehendeDateiUnveraendert() throws IOException {
        put("demo/f", b("alt"));
        assertThrows(RuntimeException.class,
                () -> storage.put("demo/f", failingAfter(b("anfang")), 100, CT));
        assertArrayEquals(b("alt"), read("demo/f"));
        assertEquals(1, files(root).size(), "Rest: " + files(root));
    }

    @Test
    void deleteZweimalOk() {
        put("demo/x/y", b("1"));
        storage.delete("demo/x/y");
        assertFalse(storage.exists("demo/x/y"));
        storage.delete("demo/x/y");
        assertFalse(storage.exists("demo/x/y"));
    }

    @Test
    void deleteFehlendOhneFehler() {
        storage.delete("demo/nie-da");
        storage.delete("demo/kein/ordner/nie-da");
    }

    @Test
    void deleteLoeschtNurDieEineDatei() throws IOException {
        put("demo/a", b("a"));
        put("demo/b", b("b"));
        storage.delete("demo/a");
        assertFalse(storage.exists("demo/a"));
        assertArrayEquals(b("b"), read("demo/b"));
    }

    @Test
    void symlinkVerzeichnisAusRootHeraus() throws IOException {
        Files.writeString(outside.resolve("secret.txt"), "geheim");
        Files.createDirectories(root.resolve("demo"));
        Files.createSymbolicLink(root.resolve("demo/link"), outside);

        try {
            byte[] got = read("demo/link/secret.txt");
            // Darf nie den Inhalt liefern
            assertFalse(java.util.Arrays.equals(b("geheim"), got), "Inhalt von außen gelesen");
            throw new AssertionError("get hätte fehlschlagen müssen");
        } catch (ApiError e) {
            assertEquals(404, e.status());
        } catch (IllegalArgumentException e) {
            // ebenfalls akzeptiert
        }
        assertFalse(storage.exists("demo/link/secret.txt"));

        assertThrows(RuntimeException.class, () -> put("demo/link/new.txt", b("x")));
        assertThrows(IllegalArgumentException.class, () -> put("demo/link/new.txt", b("x")));
        assertTrue(files(outside).stream().allMatch(p -> p.getFileName().toString().equals("secret.txt")),
                "Außen geschrieben: " + files(outside));
        assertEquals("geheim", Files.readString(outside.resolve("secret.txt")));
    }

    @Test
    void symlinkVerzeichnisPutLegtNichtsAn() throws IOException {
        Files.createDirectories(root.resolve("demo"));
        Files.createSymbolicLink(root.resolve("demo/link"), outside);
        assertThrows(RuntimeException.class, () -> put("demo/link/sub/new.txt", b("x")));
        assertTrue(files(outside).isEmpty());
        try (Stream<Path> s = Files.list(outside)) {
            assertEquals(0, s.count(), "Unterverzeichnis außen angelegt");
        }
    }

    @Test
    void symlinkAlsDatei() throws IOException {
        Path secret = outside.resolve("secret.txt");
        Files.writeString(secret, "geheim");
        Files.createDirectories(root.resolve("demo"));
        Files.createSymbolicLink(root.resolve("demo/f"), secret);

        try {
            byte[] got = read("demo/f");
            assertFalse(java.util.Arrays.equals(b("geheim"), got), "Inhalt von außen gelesen");
        } catch (ApiError e) {
            assertEquals(404, e.status());
        } catch (IllegalArgumentException e) {
            // ebenfalls akzeptiert
        }
        assertFalse(storage.exists("demo/f"));
    }

    @Test
    void symlinkAlsDateiPutSchreibtNichtDurch() throws IOException {
        Path secret = outside.resolve("secret.txt");
        Files.writeString(secret, "geheim");
        Files.createDirectories(root.resolve("demo"));
        Files.createSymbolicLink(root.resolve("demo/f"), secret);

        try {
            put("demo/f", b("ueberschrieben"));
        } catch (RuntimeException e) {
            // Ablehnen ist erlaubt
        }
        assertEquals("geheim", Files.readString(secret), "Ziel des Symlinks wurde verändert");
    }

    @Test
    void symlinkAlsDateiDeleteLoeschtZielNicht() throws IOException {
        Path secret = outside.resolve("secret.txt");
        Files.writeString(secret, "geheim");
        Files.createDirectories(root.resolve("demo"));
        Files.createSymbolicLink(root.resolve("demo/f"), secret);

        try {
            storage.delete("demo/f");
        } catch (RuntimeException e) {
            // Ablehnen ist erlaubt
        }
        assertTrue(Files.exists(secret), "Datei außerhalb gelöscht");
    }
}
