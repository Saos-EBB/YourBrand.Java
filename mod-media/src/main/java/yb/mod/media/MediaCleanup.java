package yb.mod.media;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import yb.kernel.module.ModuleContext;
import yb.ports.media.MediaProcessed;

import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * Job {@code media.cleanup} (stündlich, ohne tx): abgelaufene Chat-Medien, Waisen aus dem Journal, hängende
 * pending-Dateien, alte {@code chat_daily}-Zeilen. Jeder Schritt ist idempotent und besteht aus kurzen txs, Storage-I/O
 * läuft nie in einer tx. Ein Fehler in einem Schritt (nur Klasse im Log) stoppt die anderen nicht, am Ende wirft der Job
 * einmal, der nächste Lauf versucht es wieder.
 */
final class MediaCleanup {

    private static final Logger LOG = LoggerFactory.getLogger(MediaCleanup.class);
    /** Höchstens so viele Zeilen pro Schritt und Lauf (für Tests änderbar). */
    static volatile int batch = 500;
    /** Nach so vielen gescheiterten Löschversuchen lässt orphans() einen Journal-Eintrag liegen (WARN). */
    static final int MAX_ATTEMPTS = 10;

    private final ModuleContext ctx;
    private final MediaJournal journal;

    MediaCleanup(ModuleContext ctx, MediaJournal journal) {
        this.ctx = ctx;
        this.journal = journal;
    }

    void run() {
        RuntimeException first = null;
        for (Step s : List.<Step>of(this::expiredChat, this::orphans, this::stuckPending, this::chatDaily)) {
            try {
                s.run();
            } catch (RuntimeException e) {
                LOG.warn("media.cleanup: Schritt fehlgeschlagen ({})", e.getClass().getSimpleName());
                if (first == null) {
                    first = e;
                }
            }
        }
        if (first != null) {
            throw first;
        }
    }

    private interface Step {
        void run();
    }

    /** Zeile löschen (Commit, Schlüssel ins Journal), dann die Datei. */
    private void expiredChat() {
        List<String> keys = ctx.db().tx(null, c -> {
            List<String> out = new ArrayList<>();
            try (PreparedStatement p = c.prepareStatement(
                    "DELETE FROM media.files WHERE id IN (SELECT id FROM media.files WHERE purpose = 'chat' "
                            + "AND expires_at <= now() AND NOT (status = 'pending' AND EXISTS (SELECT 1 "
                            + "FROM kernel.scheduled_tasks t WHERE t.task_name = 'media.transcode' "
                            + "AND t.task_instance = id::text)) ORDER BY expires_at LIMIT ?) RETURNING storage_key")) {
                p.setInt(1, batch);
                try (ResultSet rs = p.executeQuery()) {
                    while (rs.next()) {
                        out.add(rs.getString(1));
                    }
                }
            }
            for (String k : out) {
                MediaJournal.addIn(c, k);
            }
            return out;
        });
        for (String k : keys) {
            deleteAndForget(k);
        }
    }

    /** Journal-Einträge älter als 1 Tag: Steht der Schlüssel in {@code files}, ist es nur der Eintrag, sonst eine Waise. */
    private void orphans() {
        List<String> old = ctx.db().tx(null, c -> {
            List<String> out = new ArrayList<>();
            try (PreparedStatement p = c.prepareStatement(
                    "SELECT storage_key FROM media.storage_journal WHERE created_at < now() - interval '1 day' "
                            + "AND attempts < ? ORDER BY attempts, created_at LIMIT ?")) {
                p.setInt(1, MAX_ATTEMPTS);
                p.setInt(2, batch);
                try (ResultSet rs = p.executeQuery()) {
                    while (rs.next()) {
                        out.add(rs.getString(1));
                    }
                }
            }
            try (PreparedStatement p = c.prepareStatement(
                    "SELECT count(*) FROM media.storage_journal WHERE attempts >= ?")) {
                p.setInt(1, MAX_ATTEMPTS);
                try (ResultSet rs = p.executeQuery()) {
                    rs.next();
                    if (rs.getLong(1) > 0) {
                        LOG.warn("media.cleanup: {} Journal-Einträge nach {} Versuchen aufgegeben (manuell prüfen)",
                                rs.getLong(1), MAX_ATTEMPTS);
                    }
                }
            }
            return out;
        });
        for (String k : old) {
            try {
                boolean inUse = Boolean.TRUE.equals(ctx.db().tx(null, c -> {
                    try (PreparedStatement p = c.prepareStatement(
                            "SELECT EXISTS (SELECT 1 FROM media.files WHERE storage_key = ?)")) {
                        p.setString(1, k);
                        try (ResultSet rs = p.executeQuery()) {
                            rs.next();
                            return rs.getBoolean(1);
                        }
                    }
                }));
                if (inUse) {
                    journal.remove(k);
                } else {
                    deleteAndForget(k);
                }
            } catch (RuntimeException e) {
                LOG.warn("media.cleanup: Journal-Eintrag nicht bearbeitet ({})", e.getClass().getSimpleName());
            }
        }
    }

    private record Stuck(UUID id, UUID owner, String key) {
    }

    /**
     * pending mit Original in {@code media/tmp/} (nach der Transkodierung wartet eine Datei auf die Prüfung, dann ist der
     * Schlüssel nicht mehr tmp), älter als 1 Tag, ohne geplanten Job {@code media.transcode} (die Rolle media darf ihre
     * eigenen Zeilen in {@code kernel.scheduled_tasks} lesen): rejected, Original löschen, Event.
     */
    private void stuckPending() {
        List<Stuck> candidates = ctx.db().tx(null, c -> {
            List<Stuck> out = new ArrayList<>();
            try (PreparedStatement p = c.prepareStatement(
                    "SELECT f.id, f.owner_id, f.storage_key FROM media.files f WHERE f.status = 'pending' "
                            + "AND f.storage_key LIKE 'media/tmp/%' AND f.created_at < now() - interval '1 day' "
                            + "AND NOT EXISTS (SELECT 1 FROM kernel.scheduled_tasks t WHERE t.task_name = 'media.transcode' "
                            + "AND t.task_instance = f.id::text) ORDER BY f.created_at LIMIT ?")) {
                p.setInt(1, batch);
                try (ResultSet rs = p.executeQuery()) {
                    while (rs.next()) {
                        out.add(new Stuck(rs.getObject(1, UUID.class), rs.getObject(2, UUID.class), rs.getString(3)));
                    }
                }
            }
            return out;
        });
        for (Stuck s : candidates) {
            try {
                // Bedingungen in der tx noch einmal: Ein später eingeplanter Job oder ein Statuswechsel gewinnt.
                boolean changed = Boolean.TRUE.equals(ctx.db().tx(s.owner(), c -> {
                    int n;
                    try (PreparedStatement p = c.prepareStatement(
                            "UPDATE media.files f SET status = 'rejected', storage_key = NULL WHERE f.id = ? AND f.status = 'pending' "
                                    + "AND f.storage_key = ? AND NOT EXISTS (SELECT 1 FROM kernel.scheduled_tasks t "
                                    + "WHERE t.task_name = 'media.transcode' AND t.task_instance = f.id::text)")) {
                        p.setObject(1, s.id());
                        p.setString(2, s.key());
                        n = p.executeUpdate();
                    }
                    if (n != 1) {
                        return false;
                    }
                    MediaJournal.addIn(c, s.key());
                    ctx.events().later(new MediaProcessed(s.id(), s.owner(), false));
                    return true;
                }));
                if (changed) {
                    LOG.warn("media.cleanup: pending-Datei {} ohne Job abgelehnt", s.id());
                    deleteAndForget(s.key());
                }
            } catch (RuntimeException e) {
                LOG.warn("media.cleanup: pending-Datei nicht bearbeitet ({})", e.getClass().getSimpleName());
            }
        }
    }

    private void chatDaily() {
        ctx.db().tx(null, c -> {
            try (PreparedStatement p = c.prepareStatement(
                    "DELETE FROM media.chat_daily WHERE day < (now() AT TIME ZONE 'UTC')::date - 2")) {
                p.executeUpdate();
            }
            return null;
        });
    }

    /** Datei löschen, danach den Journal-Eintrag. Scheitert das Löschen, bleibt der Eintrag für den nächsten Lauf. */
    private void deleteAndForget(String key) {
        try {
            ctx.storage().delete(key);
        } catch (RuntimeException e) {
            LOG.warn("media.cleanup: Datei nicht gelöscht ({})", e.getClass().getSimpleName());
            try {
                ctx.db().tx(null, c -> {
                    try (PreparedStatement p = c.prepareStatement("UPDATE media.storage_journal "
                            + "SET attempts = attempts + 1, last_error_at = now() WHERE storage_key = ?")) {
                        p.setString(1, key);
                        p.executeUpdate();
                    }
                    return null;
                });
            } catch (RuntimeException e2) {
                LOG.warn("media.cleanup: Fehlversuch nicht gezählt ({})", e2.getClass().getSimpleName());
            }
            return;
        }
        journal.remove(key);
    }
}
