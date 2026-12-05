package yb.kernel.storage;

import yb.kernel.http.ApiError;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.nio.channels.Channels;
import java.nio.channels.FileChannel;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileAttribute;
import java.nio.file.attribute.PosixFilePermissions;
import java.nio.file.FileSystems;
import java.util.regex.Pattern;

/**
 * {@link Storage} auf der lokalen Platte unter {@code <path>/<slug>/}, gebunden an ein Modul.
 *
 * <p>Sicherheit: Der Key wird per Whitelist geprüft, der Zielpfad normalisiert und muss unter dem echten Root
 * liegen. Symlinks werden nie verfolgt: Jede Komponente zwischen Root und Ziel wird mit {@code NOFOLLOW_LINKS}
 * angesehen, ein Link irgendwo auf dem Weg gilt als nicht zugreifbar ({@code get} 404, {@code exists} false,
 * {@code put}/{@code delete} {@link IllegalArgumentException}). Verzeichnisse legt {@code put} Komponente für
 * Komponente an (nie {@code createDirectories}).
 *
 * <p>Schreiben: erst in eine Temp-Datei {@code .tmp-*.part} im Zielverzeichnis, dann {@code ATOMIC_MOVE}.
 * Keys mit einem Segment, das mit {@code .tmp-} beginnt oder {@code .} heißt, sind ungültig, so sind Temp-Dateien nie
 * als Key erreichbar. Leere Elternverzeichnisse bleiben nach {@code delete} stehen. {@code contentType} wird geprüft,
 * aber nicht gespeichert.
 *
 * <p>Verzeichnisse, die diese Klasse anlegt (Root, {@code <slug>} und Unterverzeichnisse), bekommen auf POSIX-Systemen
 * {@code rwx------}. Ist der Root selbst ein Symlink, wird er im Konstruktor einmal aufgelöst ({@code toRealPath()}),
 * danach gilt der echte Pfad. Links innerhalb des Roots werden nie verfolgt.
 *
 * <p>{@code delete} auf einen Key, dessen letzte Komponente (oder ein Elternteil) ein Symlink ist, wirft
 * {@link IllegalArgumentException}: Links werden nie angefasst, auch nicht zum Löschen. Nach einem Absturz können
 * {@code .tmp-*.part}-Dateien liegen bleiben, sie werden nicht automatisch aufgeräumt.
 *
 * <p>Grenze: Zwischen Prüfung und Öffnen ist in reinem Java ein Wettlauf (TOCTOU) nicht ausschließbar. Das
 * Root-Verzeichnis darf deshalb nur für den Prozess der App schreibbar sein.
 */
public final class LocalDiskStorage implements Storage {

    private static final Pattern KEY = Pattern.compile("^[a-z][a-z0-9_]*/[A-Za-z0-9._/-]{1,200}$");
    private static final Pattern MODULE = Pattern.compile("^[a-z][a-z0-9_]*$");
    private static final String TMP_PREFIX = ".tmp-";
    /** {@code rwx------} auf POSIX, sonst keine besonderen Rechte. */
    private static final FileAttribute<?>[] DIR_ATTRS = FileSystems.getDefault().supportedFileAttributeViews()
            .contains("posix")
            ? new FileAttribute<?>[]{PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------"))}
            : new FileAttribute<?>[0];

    private final Path root;
    private final String module;

    /** {@code root} wird angelegt, falls es fehlt, und einmal mit {@code toRealPath()} aufgelöst. */
    public LocalDiskStorage(Path root, String module) {
        if (module == null || !MODULE.matcher(module).matches()) {
            throw new IllegalArgumentException("Storage: ungültiger Modulname");
        }
        try {
            Files.createDirectories(root, DIR_ATTRS);
            this.root = root.toRealPath();
        } catch (IOException e) {
            throw new UncheckedIOException("Storage: Root nicht nutzbar: " + root, e);
        }
        this.module = module;
    }

    @Override
    public void put(String key, InputStream in, long size, String contentType) {
        Path target = resolve(key);
        if (in == null) {
            throw new IllegalArgumentException("Storage: Stream fehlt");
        }
        if (size < 0) {
            throw new IllegalArgumentException("Storage: size darf nicht negativ sein");
        }
        if (contentType == null || contentType.isBlank()) {
            throw new IllegalArgumentException("Storage: contentType darf nicht leer sein");
        }
        Path parent = target.getParent();
        try {
            makeDirs(parent);
            if (!parent.toRealPath().startsWith(root)) {
                throw new IllegalArgumentException("Storage: Pfad verlässt den Root");
            }
            BasicFileAttributes existing = attrs(target);
            if (existing != null && !existing.isRegularFile()) {
                throw new IllegalArgumentException("Storage: Ziel ist keine normale Datei (Link oder Verzeichnis)");
            }
            Path tmp = Files.createTempFile(parent, TMP_PREFIX, ".part");
            boolean moved = false;
            try {
                copy(in, tmp, size);
                Files.move(tmp, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
                moved = true;
            } finally {
                if (!moved) {
                    try {
                        Files.deleteIfExists(tmp);
                    } catch (IOException ignored) {
                        // nichts mehr zu tun, die eigentliche Ausnahme zählt
                    }
                }
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** Kopiert höchstens {@code size + 1} Bytes: mehr heißt zu groß, weniger heißt falsche Größe. */
    private static void copy(InputStream in, Path tmp, long size) throws IOException {
        try (FileChannel ch = FileChannel.open(tmp, StandardOpenOption.WRITE);
             OutputStream out = Channels.newOutputStream(ch)) {
            byte[] buf = new byte[8192];
            long written = 0;
            while (true) {
                long remaining = size - written; // >= 0, kein Überlauf
                // bis zu remaining + 1 Bytes lesen (das eine Byte zu viel erkennt "zu groß"), ohne size + 1 zu bilden
                int want = remaining >= buf.length ? buf.length : (int) remaining + 1;
                int n = in.read(buf, 0, want);
                if (n < 0) {
                    break;
                }
                if (n == 0) {
                    throw new IOException("Stream lieferte 0 Bytes bei len > 0");
                }
                if (n > remaining) {
                    throw new ApiError(413, "storage.too_large");
                }
                written += n;
                out.write(buf, 0, n);
            }
            if (written < size) {
                throw new ApiError(400, "storage.size_mismatch");
            }
            out.flush();
            ch.force(true);
        }
    }

    @Override
    public InputStream get(String key) {
        Path p = resolve(key);
        try {
            BasicFileAttributes a = walk(p);
            if (a == null || !a.isRegularFile()) {
                throw new ApiError(404, "storage.not_found");
            }
            return Files.newInputStream(p, LinkOption.NOFOLLOW_LINKS);
        } catch (LinkException | NoSuchFileException e) {
            throw new ApiError(404, "storage.not_found");
        } catch (IOException e) {
            // O_NOFOLLOW auf einen Link, der nach der Prüfung entstand (ELOOP): daran erkennbar, dass das Ziel
            // jetzt ein Link ist. Jeder andere Fehler (Rechte, EMFILE, EIO) ist ein echter Fehler, kein 404.
            try {
                BasicFileAttributes now = attrs(p);
                if (now == null || now.isSymbolicLink()) {
                    throw new ApiError(404, "storage.not_found");
                }
            } catch (IOException ignored) {
                // die Ursprungsausnahme zählt
            }
            throw new UncheckedIOException(e);
        }
    }

    @Override
    public boolean exists(String key) {
        Path p = resolve(key);
        try {
            BasicFileAttributes a = walk(p);
            return a != null && a.isRegularFile();
        } catch (LinkException e) {
            return false;
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    @Override
    public void delete(String key) {
        Path p = resolve(key);
        try {
            BasicFileAttributes a = walk(p);
            if (a == null) {
                return;
            }
            if (!a.isRegularFile()) {
                throw new IllegalArgumentException("Storage: Ziel ist keine normale Datei");
            }
            Files.deleteIfExists(p);
        } catch (LinkException e) {
            throw new IllegalArgumentException("Storage: Symlink auf dem Pfad, nicht erlaubt");
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** Prüft den Key per Whitelist und liefert den normalisierten Pfad unter dem Root. */
    private Path resolve(String key) {
        if (key == null || !KEY.matcher(key).matches() || key.contains("..") || key.contains("//")
                || key.endsWith("/")) {
            throw new IllegalArgumentException("Storage: ungültiger Key, erlaubt ist " + KEY.pattern()
                    + " ohne '..', '//' und '/' am Ende");
        }
        if (!key.startsWith(module + "/")) {
            throw new IllegalArgumentException("Storage: Key muss mit '" + module + "/' beginnen");
        }
        for (String segment : key.split("/")) {
            if (segment.equals(".") || segment.startsWith(TMP_PREFIX)) {
                throw new IllegalArgumentException("Storage: Segment '.' oder '" + TMP_PREFIX + "…' ist nicht erlaubt");
            }
        }
        Path p = root.resolve(key).normalize();
        if (!p.startsWith(root) || p.equals(root)) {
            throw new IllegalArgumentException("Storage: Pfad verlässt den Root");
        }
        return p;
    }

    /**
     * Geht von Root zum Ziel und sieht jede Komponente mit NOFOLLOW_LINKS an. Gibt die Attribute des Ziels zurück,
     * {@code null} wenn es oder ein Elternteil fehlt. Ein Link auf dem Weg ist eine {@link LinkException}.
     * Zwischenstücke, die keine Verzeichnisse sind, zählen als fehlend.
     */
    private BasicFileAttributes walk(Path target) throws IOException {
        Path cur = root;
        BasicFileAttributes a = null;
        Path rel = root.relativize(target);
        int n = rel.getNameCount();
        for (int i = 0; i < n; i++) {
            cur = cur.resolve(rel.getName(i));
            a = attrs(cur);
            if (a == null) {
                return null;
            }
            if (a.isSymbolicLink()) {
                throw new LinkException();
            }
            if (i < n - 1 && !a.isDirectory()) {
                return null;
            }
        }
        return a;
    }

    /** Attribute ohne Links zu folgen, {@code null} wenn es die Datei nicht gibt. */
    private static BasicFileAttributes attrs(Path p) throws IOException {
        try {
            return Files.readAttributes(p, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        } catch (NoSuchFileException e) {
            return null;
        }
    }

    /** Legt fehlende Verzeichnisse einzeln an. Jede vorhandene Komponente muss ein echtes Verzeichnis sein. */
    private void makeDirs(Path dir) throws IOException {
        Path cur = root;
        Path rel = root.relativize(dir);
        for (int i = 0; i < rel.getNameCount(); i++) {
            cur = cur.resolve(rel.getName(i));
            try {
                Files.createDirectory(cur, DIR_ATTRS);
            } catch (FileAlreadyExistsException e) {
                BasicFileAttributes a = attrs(cur);
                if (a == null || a.isSymbolicLink() || !a.isDirectory()) {
                    throw new IllegalArgumentException("Storage: Symlink oder Datei auf dem Pfad, nicht erlaubt");
                }
            }
        }
    }

    /** Intern: ein Symlink liegt auf dem Pfad. */
    private static final class LinkException extends IOException {
        LinkException() {
            super("Symlink auf dem Pfad", null);
        }
    }
}
