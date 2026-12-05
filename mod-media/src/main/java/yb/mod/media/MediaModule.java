package yb.mod.media;

import io.javalin.http.HandlerType;
import yb.kernel.http.Access;
import yb.kernel.http.RouteClass;
import yb.kernel.jobs.OneTimeJob;
import yb.kernel.module.Module;
import yb.kernel.module.ModuleContext;

import java.util.Objects;
import java.util.Set;

/**
 * Fotos, Audio und Video: Upload (Magic Bytes, Budget, Tageslimit), Auslieferung mit Freigabe-Prüfung und Range,
 * Löschen. Die Transkodierung ({@link Transcoder}) kommt mit dem nächsten PR, bis dahin bleibt jede Datei
 * {@code pending}.
 */
public final class MediaModule implements Module {

    private final Transcoder transcoder;

    public MediaModule() {
        this(Transcoder.NOOP);
    }

    public MediaModule(Transcoder transcoder) {
        this.transcoder = Objects.requireNonNull(transcoder, "transcoder");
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
        return Set.of("media.file_info(uuid)", "media.claim(uuid, uuid, text)");
    }

    @Override
    public void start(ModuleContext ctx) {
        MediaConfig cfg = MediaConfig.parse(ctx.config());
        // Ohne storage soll der Start scheitern, nicht der erste Upload.
        ctx.storage();

        MediaUploads uploads = new MediaUploads(ctx, cfg);
        MediaServing serving = new MediaServing(ctx);

        ctx.job(new OneTimeJob<>("media.transcode", Transcode.class, (d, c) -> transcoder.process(d.fileId(), c)));
        ctx.gdpr(new MediaGdpr(ctx.storage()));

        ctx.upload("/media/upload", RouteClass.HEAVY, Access.USER, cfg.maxUploadBytes(), uploads::upload);
        ctx.route(HandlerType.GET, "/media/{id}", RouteClass.NORMAL, Access.USER, serving::serve);
        ctx.route(HandlerType.POST, "/media/{id}/delete", RouteClass.NORMAL, Access.USER, serving::delete);
    }
}
