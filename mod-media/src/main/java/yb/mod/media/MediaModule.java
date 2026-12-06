package yb.mod.media;

import io.javalin.http.HandlerType;
import yb.kernel.http.Access;
import yb.kernel.http.RouteClass;
import yb.kernel.jobs.OneTimeJob;
import yb.kernel.jobs.RecurringJob;
import yb.kernel.module.Module;
import yb.kernel.module.ModuleContext;
import yb.kernel.module.ModuleException;
import yb.ports.security.MediaReviewed;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.util.Objects;
import java.util.Set;

/**
 * Fotos, Audio und Video: Upload (Magic Bytes, Budget, Tageslimit), Auslieferung mit Freigabe-Prüfung und Range,
 * Löschen. Die Transkodierung ({@link MediaTranscoder}, Job {@code media.transcode}) läuft über externe Programme.
 */
public final class MediaModule implements Module {

    private static final Logger LOG = LoggerFactory.getLogger(MediaModule.class);

    /** {@code null}: der echte {@link MediaTranscoder}, gebaut in {@code start(ctx)}. */
    private final Transcoder transcoder;

    private final Proc.ProcFactory procs;

    private volatile MediaCleanup cleanup;

    public MediaModule() {
        this.transcoder = null;
        this.procs = cfg -> new Proc(cfg.processTimeoutSeconds(), cfg.maxParallelTranscodes());
    }

    /** Für Tests: der echte Transcoder mit einem eigenen {@link Proc}. */
    MediaModule(Proc.ProcFactory procs) {
        this.transcoder = null;
        this.procs = procs;
    }

    /** Für Tests: ein eigener Transcoder (z. B. {@link Transcoder#NOOP}, dann braucht es keine externen Programme). */
    public MediaModule(Transcoder transcoder) {
        this.transcoder = Objects.requireNonNull(transcoder, "transcoder");
        this.procs = null;
    }

    /** Für Tests: ein Lauf von {@code media.cleanup} sofort. */
    void cleanup() {
        MediaCleanup c = cleanup;
        if (c == null) {
            throw new IllegalStateException("media nicht gestartet");
        }
        c.run();
    }

    @Override
    public String name() {
        return "media";
    }

    @Override
    public Set<String> requires() {
        return Set.of("auth");
    }

    @Override
    public Set<String> dbPorts() {
        return Set.of("media.file_info(uuid)", "media.claim(uuid, uuid, text)", "media.share(uuid, uuid)",
                "media.unshare(uuid, uuid)");
    }

    @Override
    public Set<String> dbUses() {
        // Nur mit aktivem security (uses): Fall media_review für Dateien, die auf die Prüfung warten.
        return Set.of("security.create_case(text, text, text, uuid, uuid, uuid, jsonb)");
    }

    @Override
    public Set<String> uses() {
        return Set.of("security");
    }

    @Override
    public void start(ModuleContext ctx) {
        MediaConfig cfg = MediaConfig.parse(ctx.config());
        // Ohne storage soll der Start scheitern, nicht der erste Upload.
        ctx.storage();

        boolean dev = "dev".equals(ctx.tenant().slug());
        MediaJournal journal = new MediaJournal(ctx.db());
        MediaUploads uploads = new MediaUploads(ctx, cfg, journal);
        if (ctx.tenant().seedPortsAllowed()) {
            // Nur dev: Foto-Import für das Modul devseed (Review-Regel: nur devseed nutzt den Port).
            ctx.provide(yb.ports.devseed.SeedMedia.class, new MediaSeed(ctx, uploads));
        }
        MediaServing serving = new MediaServing(ctx, journal);

        if (cfg.autoApprove() && !dev) {
            throw new ModuleException("media.autoApprove ist nur im Mandanten dev erlaubt");
        }
        // Fail closed: Ohne autoApprove entscheidet security über die Freigabe, ohne security gäbe es keine Prüfung.
        if (!cfg.autoApprove() && !dev && !ctx.tenant().isModuleActive("security")) {
            throw new ModuleException("media braucht security für die Freigabe (oder autoApprove im Mandanten dev)");
        }
        Transcoder tc = transcoder;
        if (tc == null) {
            MediaTranscoder real = new MediaTranscoder(ctx, cfg, procs.create(cfg), journal);
            real.checkTools();
            tc = real;
        }
        if (cfg.autoApprove()) {
            LOG.warn("media.autoApprove ist an: Dateien werden ohne Prüfung freigegeben");
        }
        Transcoder use = tc;
        // Der echte Transcoder hält keine Verbindung, solange Prozesse laufen (siehe docs/decisions.md).
        ctx.job(use.needsTx()
                ? new OneTimeJob<>("media.transcode", Transcode.class, (d, c) -> use.process(d.fileId(), c))
                : OneTimeJob.withoutTx("media.transcode", Transcode.class, (d, c) -> use.process(d.fileId(), c)));
        // Nur security darf MediaReviewed auslösen (Review-Regel, siehe AGENTS.md).
        ctx.events().on(MediaReviewed.class, new MediaReviews(ctx.storage())::handle);
        ctx.gdpr(new MediaGdpr(ctx.storage()));
        MediaCleanup cl = new MediaCleanup(ctx, journal);
        cleanup = cl;
        // Ohne tx: Storage-I/O hält keine Verbindung, jeder Schritt öffnet kurze txs selbst.
        ctx.job(RecurringJob.everyWithoutTx("media.cleanup", Duration.ofHours(1), c -> cl.run()));

        ctx.upload("/media/upload", RouteClass.HEAVY, Access.USER, cfg.maxUploadBytes(), uploads::upload);
        // Vor /media/{id}: der feste Pfad gewinnt, "budget" ist keine Datei-Id.
        ctx.route(HandlerType.GET, "/media/budget", RouteClass.LIGHT, Access.USER, c -> uploads.budget(c));
        ctx.route(HandlerType.GET, "/media/{id}", RouteClass.NORMAL, Access.USER, serving::serve);
        ctx.route(HandlerType.POST, "/media/{id}/delete", RouteClass.NORMAL, Access.USER, serving::delete);
    }
}
