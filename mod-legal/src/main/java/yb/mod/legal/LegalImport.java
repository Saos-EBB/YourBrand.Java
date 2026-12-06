package yb.mod.legal;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import yb.kernel.db.ModuleDb;
import yb.kernel.module.ModuleException;

import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.ArrayList;
import java.util.List;

/**
 * Liest {@code <tenantDir>/legal/<kind>.<lang>.md} und legt eine neue Version an, wenn der SHA-256 vom neuesten Stand
 * abweicht. Läuft in einer tx unter einem Advisory Lock, damit zwei JVMs (Blue-Green) keine doppelte Version anlegen.
 */
final class LegalImport {

    private static final Logger LOG = LoggerFactory.getLogger(LegalImport.class);
    /** Die letzten drei sind Einwilligungstexte für sensible Profilfelder (Art. 9 DSGVO), alle optional. */
    static final List<String> KINDS = List.of("terms", "privacy", "imprint",
            "art9_orientation", "art9_religion", "art9_health");
    private static final List<String> REQUIRED = List.of("terms", "privacy");
    private static final int MAX_BYTES = 1024 * 1024;
    /** Advisory-Lock-Namespace (ASCII "LEGA") und Schlüssel des Imports, Zwei-int-Form. */
    private static final int LOCK_NAMESPACE = 0x4C454741;
    private static final int LOCK_IMPORT = 1;

    private LegalImport() {
    }

    private record Found(String kind, String lang, String body, byte[] sha) {
    }

    static void run(ModuleDb db, Path moduleDir, String slug, String defaultLang, List<String> languages) {
        Path dir = moduleDir;
        boolean dev = slug.equals("dev");
        // Dateien vor der tx lesen: ein fehlendes Pflichtdokument bricht den Start ab, ohne die DB anzufassen.
        List<Found> found = new ArrayList<>();
        for (String lang : languages) {
            for (String kind : KINDS) {
                Path file = dir.resolve(kind + "." + lang + ".md");
                boolean required = lang.equals(defaultLang) && REQUIRED.contains(kind);
                BasicFileAttributes attrs = attributes(file);
                if (attrs == null) {
                    if (!required) {
                        LOG.info("legal: {} nicht vorhanden, übersprungen", file);
                        continue;
                    }
                    if (!dev) {
                        throw new ModuleException("Modul legal: Pflichtdokument fehlt: " + file);
                    }
                    writePlaceholder(file, kind, lang);
                } else if (!attrs.isRegularFile()) {
                    throw new ModuleException("Modul legal: " + file + " ist keine normale Datei (Symlink, Ordner oder anderes)");
                }
                String body = normalize(decode(read(file), file));
                if (body.isEmpty()) {
                    if (required) {
                        throw new ModuleException("Modul legal: Pflichtdokument ist leer: " + file);
                    }
                    LOG.info("legal: {} ist leer, übersprungen", file);
                    continue;
                }
                found.add(new Found(kind, lang, body, sha256(body.getBytes(StandardCharsets.UTF_8))));
            }
        }
        db.tx(null, c -> {
            try (PreparedStatement p = c.prepareStatement("SELECT pg_advisory_xact_lock(?, ?)")) {
                p.setInt(1, LOCK_NAMESPACE);
                p.setInt(2, LOCK_IMPORT);
                p.execute();
            }
            try (PreparedStatement p = c.prepareStatement(
                    "INSERT INTO legal.state (id, default_lang) VALUES (true, ?) "
                            + "ON CONFLICT (id) DO UPDATE SET default_lang = EXCLUDED.default_lang")) {
                p.setString(1, defaultLang);
                p.executeUpdate();
            }
            for (Found f : found) {
                int latest = 0;
                byte[] latestSha = null;
                try (PreparedStatement p = c.prepareStatement(
                        "SELECT version, sha256 FROM legal.documents WHERE kind = ? AND lang = ? "
                                + "ORDER BY version DESC LIMIT 1")) {
                    p.setString(1, f.kind());
                    p.setString(2, f.lang());
                    try (ResultSet rs = p.executeQuery()) {
                        if (rs.next()) {
                            latest = rs.getInt(1);
                            latestSha = rs.getBytes(2);
                        }
                    }
                }
                if (latestSha != null && MessageDigest.isEqual(latestSha, f.sha())) {
                    continue;
                }
                try (PreparedStatement p = c.prepareStatement(
                        "INSERT INTO legal.documents (kind, lang, version, body, sha256) VALUES (?, ?, ?, ?, ?) "
                                + "ON CONFLICT (kind, lang, version) DO NOTHING")) {
                    p.setString(1, f.kind());
                    p.setString(2, f.lang());
                    p.setInt(3, latest + 1);
                    p.setString(4, f.body());
                    p.setBytes(5, f.sha());
                    if (p.executeUpdate() == 1) {
                        LOG.info("legal: {} {} Version {}", f.kind(), f.lang(), latest + 1);
                    }
                }
            }
            return null;
        });
    }

    /** Attribute ohne Symlinks zu folgen, {@code null} wenn es den Pfad nicht gibt. */
    private static BasicFileAttributes attributes(Path file) {
        try {
            return Files.readAttributes(file, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        } catch (NoSuchFileException e) {
            return null;
        } catch (IOException e) {
            throw new ModuleException("Modul legal: " + file + " nicht lesbar", e);
        }
    }

    private static byte[] read(Path file) {
        try (InputStream in = Files.newInputStream(file, LinkOption.NOFOLLOW_LINKS)) {
            byte[] bytes = in.readNBytes(MAX_BYTES + 1);
            if (bytes.length > MAX_BYTES) {
                throw new ModuleException("Modul legal: " + file + " ist größer als " + MAX_BYTES + " Bytes");
            }
            return bytes;
        } catch (IOException e) {
            throw new ModuleException("Modul legal: " + file + " nicht lesbar", e);
        }
    }

    /** BOM weg, Zeilenenden LF, außen gestrippt, genau ein {@code \n} am Ende (leer bleibt leer). */
    static String normalize(String text) {
        int start = 0;
        while (start < text.length() && text.charAt(start) == '\uFEFF') {
            start++;
        }
        String t = text.substring(start).replace("\r\n", "\n").replace('\r', '\n').strip();
        return t.isEmpty() ? t : t + "\n";
    }

    private static String decode(byte[] bytes, Path file) {
        try {
            String text = StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes)).toString();
            if (text.indexOf('\0') >= 0) {
                throw new ModuleException("Modul legal: " + file + " enthält ein NUL-Zeichen");
            }
            return text;
        } catch (CharacterCodingException e) {
            throw new ModuleException("Modul legal: " + file + " ist kein gültiges UTF-8");
        }
    }

    private static byte[] sha256(byte[] bytes) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(bytes);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 fehlt in der JVM", e);
        }
    }

    /** Nur im Mandanten dev: Platzhalter, damit ein frischer Checkout startet. */
    private static void writePlaceholder(Path file, String kind, String lang) {
        String text = lang.equals("de")
                ? "Platzhalter für " + kind + " (nur Entwicklung).\n\nDieser Text ersetzt kein Rechtsdokument.\n"
                : "Placeholder for " + kind + " (development only).\n\nThis text is not a legal document.\n";
        try {
            Files.createDirectories(file.getParent());
            // CREATE_NEW: eine vorhandene Datei (auch ein Symlink) wird nie überschrieben oder verfolgt.
            try (var out = Files.newOutputStream(file, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE,
                    LinkOption.NOFOLLOW_LINKS)) {
                out.write(text.getBytes(StandardCharsets.UTF_8));
            } catch (FileAlreadyExistsException e) {
                throw new ModuleException("Modul legal: " + file + " entstand während des Starts", e);
            }
            LOG.warn("legal: Platzhalter {} angelegt (nur Mandant dev)", file);
        } catch (IOException e) {
            throw new ModuleException("Modul legal: Platzhalter " + file + " nicht schreibbar", e);
        }
    }
}
