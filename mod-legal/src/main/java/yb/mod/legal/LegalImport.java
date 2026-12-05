package yb.mod.legal;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import yb.kernel.db.ModuleDb;
import yb.kernel.module.ModuleException;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;

/**
 * Liest {@code <tenantDir>/legal/<kind>.<lang>.md} und legt eine neue Version an, wenn der SHA-256 vom neuesten Stand
 * abweicht. Läuft in einer tx unter einem Advisory Lock, damit zwei JVMs (Blue-Green) keine doppelte Version anlegen.
 */
final class LegalImport {

    private static final Logger LOG = LoggerFactory.getLogger(LegalImport.class);
    static final List<String> KINDS = List.of("terms", "privacy", "imprint");
    private static final List<String> REQUIRED = List.of("terms", "privacy");
    private static final int MAX_BYTES = 1024 * 1024;

    private LegalImport() {
    }

    private record Found(String kind, String lang, String body, byte[] sha) {
    }

    static void run(ModuleDb db, Path tenantDir, String slug, String defaultLang, List<String> languages) {
        Path dir = tenantDir.resolve("legal");
        boolean dev = slug.equals("dev");
        // Dateien vor der tx lesen: ein fehlendes Pflichtdokument bricht den Start ab, ohne die DB anzufassen.
        List<Found> found = new ArrayList<>();
        for (String lang : languages) {
            for (String kind : KINDS) {
                Path file = dir.resolve(kind + "." + lang + ".md");
                if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) {
                    if (lang.equals(defaultLang) && REQUIRED.contains(kind)) {
                        if (!dev) {
                            throw new ModuleException("Modul legal: Pflichtdokument fehlt: " + file);
                        }
                        writePlaceholder(file, kind, lang);
                    } else {
                        LOG.info("legal: {} nicht vorhanden, übersprungen", file);
                        continue;
                    }
                }
                byte[] bytes = read(file);
                found.add(new Found(kind, lang, decode(bytes, file), sha256(bytes)));
            }
        }
        db.tx(null, c -> {
            try (Statement s = c.createStatement()) {
                s.execute("SELECT pg_advisory_xact_lock(hashtext('legal.import'))");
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

    private static byte[] read(Path file) {
        try {
            if (Files.size(file) > MAX_BYTES) {
                throw new ModuleException("Modul legal: " + file + " ist größer als " + MAX_BYTES + " Bytes");
            }
            return Files.readAllBytes(file);
        } catch (IOException e) {
            throw new ModuleException("Modul legal: " + file + " nicht lesbar", e);
        }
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
            Files.writeString(file, text);
            LOG.warn("legal: Platzhalter {} angelegt (nur Mandant dev)", file);
        } catch (IOException e) {
            throw new ModuleException("Modul legal: Platzhalter " + file + " nicht schreibbar", e);
        }
    }
}
