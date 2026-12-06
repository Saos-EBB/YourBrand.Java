package yb.mod.media;

import yb.kernel.storage.Storage;
import yb.ports.security.MediaReviewed;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;

/**
 * Abo auf {@link MediaReviewed}: freigegeben oder abgelehnt. Wirkt nur auf {@code pending}. Eine noch nicht
 * transkodierte Datei ({@code media/tmp/…}) wird nie freigegeben (sonst läge das Original mit Metadaten
 * ungeprüft im Netz), abgelehnt werden darf sie.
 */
final class MediaReviews {

    private final Storage storage;

    MediaReviews(Storage storage) {
        this.storage = storage;
    }

    void handle(MediaReviewed e, Connection c) throws SQLException {
        if (e.fileId() == null) {
            return;
        }
        if (e.approved()) {
            try (PreparedStatement p = c.prepareStatement(
                    "UPDATE media.files SET status = 'approved' WHERE id = ? AND status = 'pending' "
                            + "AND storage_key NOT LIKE 'media/tmp/%'")) {
                p.setObject(1, e.fileId());
                p.executeUpdate();
            }
            return;
        }
        String key = null;
        try (PreparedStatement p = c.prepareStatement(
                "UPDATE media.files f SET status = 'rejected', storage_key = NULL "
                        + "FROM (SELECT id, storage_key AS old_key FROM media.files WHERE id = ? FOR UPDATE) o "
                        + "WHERE f.id = o.id AND f.status = 'pending' RETURNING o.old_key")) {
            p.setObject(1, e.fileId());
            try (ResultSet rs = p.executeQuery()) {
                if (rs.next()) {
                    key = rs.getString(1);
                }
            }
        }
        if (key != null) {
            // Journal in derselben tx, Löschen danach: Scheitert es, bleibt der Eintrag und media.cleanup räumt auf.
            MediaJournal.addIn(c, key);
            try {
                storage.delete(key);
                MediaJournal.removeIn(c, key);
            } catch (RuntimeException ex) {
                org.slf4j.LoggerFactory.getLogger(MediaReviews.class)
                        .warn("media: abgelehnte Datei {} nicht gelöscht ({})", e.fileId(), ex.getClass().getSimpleName());
            }
        }
    }
}
