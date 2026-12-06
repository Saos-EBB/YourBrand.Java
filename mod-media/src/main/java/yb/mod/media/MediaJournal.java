package yb.mod.media;

import yb.kernel.db.ModuleDb;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;

/**
 * Journal der Storage-Schlüssel (Tabelle {@code media.storage_journal}). Der Storage-Port kann nicht auflisten, deshalb
 * trägt media jeden Schlüssel vor dem {@code put} ein und entfernt ihn, sobald die Datei in {@code files} steht oder
 * gelöscht ist. Was länger im Journal bleibt und in keiner Zeile steht, ist eine Waise ({@link MediaCleanup}).
 */
final class MediaJournal {

    private final ModuleDb db;

    MediaJournal(ModuleDb db) {
        this.db = db;
    }

    /** Eigene kurze tx, vor dem {@code put}. */
    void add(String key) {
        db.tx(null, c -> {
            addIn(c, key);
            return null;
        });
    }

    /** Eigene kurze tx, nach erfolgreichem Löschen der Datei. */
    void remove(String key) {
        db.tx(null, c -> {
            removeIn(c, key);
            return null;
        });
    }

    static void addIn(Connection c, String key) throws SQLException {
        try (PreparedStatement p = c.prepareStatement(
                "INSERT INTO media.storage_journal (storage_key) VALUES (?) ON CONFLICT DO NOTHING")) {
            p.setString(1, key);
            p.executeUpdate();
        }
    }

    static void removeIn(Connection c, String key) throws SQLException {
        try (PreparedStatement p = c.prepareStatement("DELETE FROM media.storage_journal WHERE storage_key = ?")) {
            p.setString(1, key);
            p.executeUpdate();
        }
    }
}
