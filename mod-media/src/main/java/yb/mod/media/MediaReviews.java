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
                "UPDATE media.files SET status = 'rejected' WHERE id = ? AND status = 'pending' RETURNING storage_key")) {
            p.setObject(1, e.fileId());
            try (ResultSet rs = p.executeQuery()) {
                if (rs.next()) {
                    key = rs.getString(1);
                }
            }
        }
        if (key != null) {
            storage.delete(key);
        }
    }
}
