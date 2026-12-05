package yb.kernel.http;

import com.fasterxml.jackson.annotation.JsonInclude;
import io.javalin.Javalin;
import io.javalin.config.JettyConfig;
import io.javalin.config.RoutesConfig;
import io.javalin.http.ContentType;
import io.javalin.http.Context;
import io.javalin.http.HttpResponseException;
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
        return start(cfg, jetty -> { }, routes);
    }

    /** Wie oben, {@code jetty} stellt zusätzlich Jetty ein (z. B. die WebSocket-Factory). */
    public static Javalin start(TenantConfig.Http cfg, Consumer<JettyConfig> jetty, Consumer<RoutesConfig> routes) {
        return Javalin.create(config -> {
            jetty.accept(config.jetty);
            config.concurrency.useVirtualThreads = true;
            config.startup.showJavalinBanner = false;
            config.jetty.port = cfg.port();
            config.http.maxRequestSize = cfg.maxRequestBytes();
            config.http.prefer405over404 = true;

            config.routes.before(HttpServer::securityHeaders);
            config.routes.exception(ApiError.class, (e, ctx) -> problem(ctx, e.status(), e.code(), null));
            config.routes.exception(HttpResponseException.class, HttpServer::javalinResponse);
            config.routes.exception(Exception.class, (e, ctx) -> {
                String logId = UUID.randomUUID().toString();
                LOG.error("Unerwarteter Fehler bei {} {}, logId={}", ctx.method(), ctx.path(), logId, e);
                problem(ctx, 500, "http.internal", logId);
            });

            routes.accept(config.routes);
        }).start();
    }

    /**
     * Javalins eigene Antwort-Exceptions: die eigenen 404/405/413 (unbekannter Pfad, falsche Methode, Body zu groß)
     * und alles, was ein Handler wirft (BadRequestResponse usw.). Ihre Message kann Nutzereingaben enthalten
     * und geht deshalb nur auf DEBUG ins Log, nie in die Antwort. Unter 400 (Redirects usw.) nur der Status.
     */
    private static void javalinResponse(HttpResponseException e, Context ctx) {
        LOG.debug("{} {}: {} {}", ctx.method(), ctx.path(), e.getStatus(), e.getMessage());
        if (e.getStatus() < 400) {
            ctx.status(e.getStatus());
            return;
        }
        problem(ctx, e.getStatus(), codeFor(e.getStatus()), null);
    }

    private static String codeFor(int status) {
        return switch (status) {
            case 400 -> "http.bad_request";
            case 401 -> "http.unauthorized";
            case 403 -> "http.forbidden";
            case 404 -> "http.not_found";
            case 405 -> "http.method_not_allowed";
            case 409 -> "http.conflict";
            case 413 -> "http.too_large";
            default -> "http.status_" + status;
        };
    }

    private static void securityHeaders(Context ctx) {
        ctx.header("X-Content-Type-Options", "nosniff");
        ctx.header("Referrer-Policy", "no-referrer");
        ctx.header("X-Frame-Options", "DENY");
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
