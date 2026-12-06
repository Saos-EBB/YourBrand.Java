package yb.mod.media;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.UUID;

/**
 * Bearbeitet eine hochgeladene Datei (Job {@code media.transcode}). {@code c} ist die tx des Jobs unter der Rolle
 * media. Muss idempotent sein: Der Job kann wiederholt werden. Die Implementierung von PR A tut nichts.
 */
public interface Transcoder {

    void process(UUID fileId, Connection c) throws SQLException;

    /** {@code false}: der Job läuft ohne tx ({@code c} ist null) und öffnet kurze Transaktionen selbst. */
    default boolean needsTx() {
        return true;
    }

    /** Bis zur Transkodierung (PR B): die Datei bleibt {@code pending}. */
    Transcoder NOOP = (fileId, c) -> {
    };
}
