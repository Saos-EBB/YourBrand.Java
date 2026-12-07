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
import yb.kernel.texts.Texts;

import jakarta.servlet.DispatcherType;
import org.eclipse.jetty.ee10.servlet.FilterHolder;

import java.util.EnumSet;
import java.util.List;
import java.util.Set;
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

    /**
     * Startet den Server. {@code routes} registriert die Routen (Kernel und Module). {@code texts} liefert den
     * {@code title} der Fehler, in der Standardsprache.
     */
    public static Javalin start(TenantConfig.Http cfg, Texts texts, Consumer<RoutesConfig> routes) {
        return start(cfg, texts, jetty -> { }, routes);
    }

    /** Wie oben, {@code jetty} stellt zusätzlich Jetty ein (z. B. die WebSocket-Factory). */
    public static Javalin start(TenantConfig.Http cfg, Texts texts, Consumer<JettyConfig> jetty,
                                Consumer<RoutesConfig> routes) {
        return start(cfg, texts, jetty, cfg.maxRequestBytes(), null, routes);
    }

    /** Ohne HTML-Fehlerseiten. */
    public static Javalin start(TenantConfig.Http cfg, Texts texts, Consumer<JettyConfig> jetty, long maxBodyBytes,
                                Consumer<RoutesConfig> routes) {
        return start(cfg, texts, jetty, maxBodyBytes, null, routes);
    }

    /** Ohne Upload-Routen. */
    public static Javalin start(TenantConfig.Http cfg, Texts texts, Consumer<JettyConfig> jetty, ErrorPages errorPages,
                                Consumer<RoutesConfig> routes) {
        return start(cfg, texts, jetty, cfg.maxRequestBytes(), errorPages, routes);
    }

    /**
     * Wie oben. {@code maxBodyBytes} ist Javalins globales {@code maxRequestSize}: das größte Upload-Limit, mindestens
     * {@code http.maxRequestBytes}. Normale Routen begrenzt trotzdem {@link BodyLimitFilter} auf {@code maxRequestBytes}.
     * {@code errorPages} rendert die HTML-Fehlerseite, wenn der Client HTML erwartet ({@code null}: immer problem+json).
     */
    public static Javalin start(TenantConfig.Http cfg, Texts texts, Consumer<JettyConfig> jetty, long maxBodyBytes,
                                ErrorPages errorPages, Consumer<RoutesConfig> routes) {
        TrustedProxies proxies = TrustedProxies.parse(cfg.trustedProxies());
        Set<String> allowedOrigins = Set.copyOf(cfg.allowedOrigins());
        return Javalin.create(config -> {
            jetty.accept(config.jetty);
            config.jetty.modifyServletContextHandler(h -> h.addFilter(
                    new FilterHolder(new BodyLimitFilter(cfg.maxRequestBytes(), proxies)), "/*",
                    EnumSet.of(DispatcherType.REQUEST)));
            config.concurrency.useVirtualThreads = true;
            config.startup.showJavalinBanner = false;
            config.jetty.port = cfg.port();
            config.http.maxRequestSize = Math.max(cfg.maxRequestBytes(), maxBodyBytes);
            config.http.prefer405over404 = true;

            config.routes.before(HttpServer::securityHeaders);
            config.routes.before(ctx -> csrf(ctx, allowedOrigins));
            config.routes.exception(ApiError.class, (e, ctx) -> problem(ctx, texts, errorPages, e.status(), e.code(), null));
            config.routes.exception(HttpResponseException.class,
                    (e, ctx) -> javalinResponse(e, ctx, texts, errorPages));
            config.routes.exception(Exception.class, (e, ctx) -> {
                String logId = UUID.randomUUID().toString();
                LOG.error("Unerwarteter Fehler bei {} {}, logId={}", ctx.method(), ctx.path(), logId, e);
                problem(ctx, texts, errorPages, 500, "http.internal", logId);
            });

            routes.accept(config.routes);
        }).start();
    }

    /**
     * Javalins eigene Antwort-Exceptions: die eigenen 404/405/413 (unbekannter Pfad, falsche Methode, Body zu groß)
     * und alles, was ein Handler wirft (BadRequestResponse usw.). Ihre Message kann Nutzereingaben enthalten
     * und geht deshalb nur auf DEBUG ins Log, nie in die Antwort. Unter 400 (Redirects usw.) nur der Status.
     */
    private static void javalinResponse(HttpResponseException e, Context ctx, Texts texts, ErrorPages errorPages) {
        LOG.debug("{} {}: {} {}", ctx.method(), ctx.path(), e.getStatus(), e.getMessage());
        if (e.getStatus() < 400) {
            ctx.status(e.getStatus());
            return;
        }
        problem(ctx, texts, errorPages, e.getStatus(), codeFor(e.getStatus()), null);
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

    /** Strenge CSP: nur eigene Quellen, kein Inline-JS, kein Inline-CSS, keine Frames, keine fremden Formularziele. */
    public static final String CSP = "default-src 'self'; script-src 'self'; style-src 'self'; "
            + "img-src 'self' blob: data:; media-src 'self' blob:; connect-src 'self'; frame-ancestors 'none'; "
            + "base-uri 'self'; form-action 'self'; object-src 'none'";

    private static final List<String> WRITING = List.of("POST", "PUT", "PATCH", "DELETE");

    private static void securityHeaders(Context ctx) {
        ctx.header("X-Content-Type-Options", "nosniff");
        ctx.header("Referrer-Policy", "no-referrer");
        ctx.header("X-Frame-Options", "DENY");
        ctx.header("Content-Security-Policy", CSP);
    }

    /**
     * CSRF-Schutz für jeden schreibenden Request (POST, PUT, PATCH, DELETE): {@code Origin} muss exakt in
     * {@code http.allowedOrigins} stehen. Fehlt {@code Origin} oder ist er {@code null}, genügt
     * {@code Sec-Fetch-Site: same-origin}: Chromium schickt bei {@code Referrer-Policy: no-referrer} für Formulare
     * {@code Origin: null}, und {@code Sec-Fetch-Site} kann eine Seite nicht setzen.
     * Sonst 403 {@code http.csrf}. Setzt voraus, dass Session-Cookies {@code SameSite=Lax} (oder strenger) sind.
     */
    private static void csrf(Context ctx, Set<String> allowedOrigins) {
        if (!WRITING.contains(ctx.method().name())) {
            return;
        }
        String origin = ctx.header("Origin");
        boolean ok = origin != null && !"null".equals(origin)
                ? allowedOrigins.contains(origin)
                : "same-origin".equals(ctx.header("Sec-Fetch-Site"));
        if (!ok) {
            throw new ApiError(403, "http.csrf");
        }
    }

    private static void problem(Context ctx, Texts texts, ErrorPages errorPages, int status, String code, String logId) {
        String title = texts.get(texts.defaultLanguage(), code);
        // Fehler hängen vom Accept des Clients ab und gehören nie in einen gemeinsamen Cache.
        ctx.header("Vary", "Accept, X-Requested-With");
        ctx.header("Cache-Control", "private, no-store");
        if (errorPages != null && Negotiation.prefersHtml(ctx)) {
            try {
                String html = errorPages.html(ctx, status, title, logId);
                ctx.status(status).contentType("text/html; charset=utf-8").result(html);
                return;
            } catch (RuntimeException e) {
                LOG.error("Fehlerseite nicht renderbar bei {} {}, weiter mit problem+json", ctx.method(), ctx.path(), e);
            }
        }
        ctx.status(status)
                .json(new Problem("about:blank", title, status, code, logId))
                .contentType(ContentType.APPLICATION_PROBLEM_JSON);
    }

    /** RFC 9457. {@code title} ist der Text zum {@code code} in der Standardsprache, ohne Text der Code selbst. */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    record Problem(String type, String title, int status, String code, String logId) {
    }
}
