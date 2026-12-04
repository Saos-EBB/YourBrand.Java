package yb.kernel.http;

import com.fasterxml.jackson.annotation.JsonInclude;
import io.javalin.Javalin;
import io.javalin.config.RoutesConfig;
import io.javalin.http.ContentType;
import io.javalin.http.Context;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import yb.kernel.config.TenantConfig;

import java.util.UUID;
import java.util.function.Consumer;

/**
 * Baut den Javalin-Server des Kernels: Security-Header auf jeder Antwort, Request-Größe aus der Config
 * und das zentrale Fehler-Mapping auf {@code application/problem+json} (RFC 9457).
 */
public final class HttpServer {

    private static final Logger LOG = LoggerFactory.getLogger(HttpServer.class);

    private HttpServer() {
    }

    /** Startet den Server. {@code routes} registriert die Routen (Kernel und Module). */
    public static Javalin start(TenantConfig.Http cfg, Consumer<RoutesConfig> routes) {
        return Javalin.create(config -> {
            config.concurrency.useVirtualThreads = true;
            config.startup.showJavalinBanner = false;
            config.jetty.port = cfg.port();
            config.http.maxRequestSize = cfg.maxRequestBytes();
            config.http.prefer405over404 = true;

            config.routes.before(HttpServer::securityHeaders);
            config.routes.exception(ApiError.class, (e, ctx) -> problem(ctx, e.status(), e.code(), null));
            config.routes.exception(Exception.class, (e, ctx) -> {
                String logId = UUID.randomUUID().toString();
                LOG.error("Unerwarteter Fehler bei {} {}, logId={}", ctx.method(), ctx.path(), logId, e);
                problem(ctx, 500, "http.internal", logId);
            });
            // Javalin meldet 404, 405 und 413 selbst. Ein ApiError mit demselben Status bleibt unangetastet.
            config.routes.error(404, ctx -> problemUnlessSet(ctx, "http.not_found"));
            config.routes.error(405, ctx -> problemUnlessSet(ctx, "http.method_not_allowed"));
            config.routes.error(413, ctx -> problemUnlessSet(ctx, "http.too_large"));

            routes.accept(config.routes);
        }).start();
    }

    private static void securityHeaders(Context ctx) {
        ctx.header("X-Content-Type-Options", "nosniff");
        ctx.header("Referrer-Policy", "no-referrer");
        ctx.header("X-Frame-Options", "DENY");
    }

    private static void problemUnlessSet(Context ctx, String code) {
        String current = ctx.res().getContentType();
        if (current == null || !current.startsWith(ContentType.APPLICATION_PROBLEM_JSON.getMimeType())) {
            problem(ctx, ctx.statusCode(), code, null);
        }
    }

    private static void problem(Context ctx, int status, String code, String logId) {
        ctx.status(status)
                .json(new Problem("about:blank", code, status, code, logId))
                .contentType(ContentType.APPLICATION_PROBLEM_JSON);
    }

    /** RFC 9457. {@code title} ist bis zu den Texten (Schritt 8) der {@code code}. */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    record Problem(String type, String title, int status, String code, String logId) {
    }
}
