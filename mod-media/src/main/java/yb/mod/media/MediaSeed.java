package yb.mod.media;

import yb.kernel.module.ModuleContext;
import yb.ports.devseed.SeedMedia;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.UUID;

/**
 * {@link SeedMedia} für das Modul devseed. Wird nur im Mandanten dev registriert. Das Foto geht denselben Weg wie ein
 * Upload mit {@code purpose=profile} ({@link MediaUploads#store}: Magic Bytes, Journal, reserve, Job transcode).
 */
final class MediaSeed implements SeedMedia {

    /** Mehr braucht ein generiertes 400x400-Bild nie: kein Seed-Weg für große Dateien. */
    private static final int MAX_BYTES = 1 << 20;

    private final ModuleContext ctx;
    private final MediaUploads uploads;

    MediaSeed(ModuleContext ctx, MediaUploads uploads) {
        this.ctx = ctx;
        this.uploads = uploads;
    }

    @Override
    public UUID importPhoto(UUID owner, byte[] png) {
        if (owner == null || png == null || png.length == 0 || png.length > MAX_BYTES) {
            throw new IllegalArgumentException("seed: Foto ungültig");
        }
        try {
            return uploads.store(owner, "photo", "profile", png.length, new ByteArrayInputStream(png));
        } catch (RuntimeException e) {
            throw e;
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        } catch (Exception e) {
            throw new IllegalStateException("seed: Foto nicht gespeichert (" + e.getClass().getSimpleName() + ")", e);
        }
    }

    @Override
    public java.util.Optional<UUID> findProfilePhoto(UUID owner) {
        return ctx.db().tx(null, c -> {
            try (PreparedStatement p = c.prepareStatement("SELECT id FROM media.files WHERE owner_id = ? AND kind = 'photo' "
                    + "AND purpose = 'profile' AND status IN ('pending', 'approved') ORDER BY created_at LIMIT 1")) {
                p.setObject(1, owner);
                try (ResultSet rs = p.executeQuery()) {
                    return rs.next() ? java.util.Optional.of(rs.getObject(1, UUID.class)) : java.util.Optional.<UUID>empty();
                }
            }
        });
    }

    @Override
    public boolean isApproved(UUID file) {
        return ctx.db().tx(null, c -> {
            try (PreparedStatement p = c.prepareStatement("SELECT status FROM media.files WHERE id = ?")) {
                p.setObject(1, file);
                try (ResultSet rs = p.executeQuery()) {
                    return rs.next() && "approved".equals(rs.getString(1));
                }
            }
        });
    }
}
