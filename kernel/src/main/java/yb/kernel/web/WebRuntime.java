package yb.kernel.web;

import gg.jte.Content;
import io.javalin.config.RoutesConfig;
import io.javalin.http.Context;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import yb.kernel.config.TenantConfig;
import yb.kernel.http.Access;
import yb.kernel.http.ErrorPages;
import yb.kernel.http.Http;
import yb.kernel.http.Negotiation;
import yb.kernel.http.NavEntry;
import yb.kernel.http.Principal;
import yb.kernel.module.ModuleException;
import yb.kernel.texts.Texts;

import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Pattern;

/**
 * Seiten des Kernels: jte-Engine, Layout, Navigation, statische Dateien, Startseite {@code /} und HTML-Fehlerseiten.
 * Eine Instanz pro Mandant, {@link Web#render} findet sie über ein Request-Attribut.
 */
public final class WebRuntime {

    private static final Logger LOG = LoggerFactory.getLogger(WebRuntime.class);

    /** Arbeitsordner für {@code http.devTemplates}, Default der aktuelle Ordner (Repo-Root). Nur für Tests gedacht. */
    public static final String DEV_ROOT_PROPERTY = "yb.devTemplates.root";
    static final String ATTR = "yb.web";
    static final String LAYOUT = "kernel/layout.jte";
    /** {@code <modul>/<name>.jte}, auch in Unterordnern. */
    private static final Pattern TEMPLATE = Pattern.compile("^[a-z][a-z0-9_]*(/[A-Za-z0-9_-]{1,60}){1,6}\\.jte$");

    private final String tenantName;
    private final Texts texts;
    private final List<NavEntry> nav;
    private final Templates templates;
    private final StaticAssets assets;

    /**
     * {@code loaders}: Modulname → ClassLoader mit seinen {@code static/<modul>/}-Dateien, inklusive {@code kernel}.
     */
    public WebRuntime(TenantConfig cfg, Texts texts, Map<String, ClassLoader> loaders, List<NavEntry> nav) {
        this.tenantName = cfg.name();
        this.texts = texts;
        this.nav = List.copyOf(nav);
        boolean dev = cfg.http().devTemplates();
        this.templates = dev ? Templates.dev(Path.of(System.getProperty(DEV_ROOT_PROPERTY, "")), cfg.modules()) : Templates.precompiled();
        this.assets = new StaticAssets(loaders, cfg.themeOrDefault(), dev);
        if (dev) {
            LOG.warn("http.devTemplates ist an: Templates aus dem Quellordner, Assets ohne Cache. Nur für Entwicklung.");
        }
    }

    /** Hängt {@code /static/*} und das Request-Attribut für {@link Web#render} ein. */
    public void install(RoutesConfig routes) {
        routes.before(ctx -> ctx.attribute(ATTR, this));
        routes.get("/static/*", assets::serve);
    }

    /**
     * Die Startseite {@code /}. Sie hängt als Kernel-Route in {@code ModuleRoutes} (LoadGuard LIGHT, Principal),
     * damit der Resolver nie ohne Limit läuft.
     */
    public void startPage(Context ctx) {
        respond(ctx, "kernel/start.jte", null);
    }

    /** Die HTML-Fehlerseite für {@code HttpServer}: immer im Layout, Status und Titel aus den Texten. */
    public ErrorPages errorPages() {
        return (ctx, status, title, logId) -> {
            Page page = page(ctx, status + " – " + title + " – " + tenantName, false);
            return layout(page, templates.render("kernel/error.jte",
                    params(page, new ErrorView(status, title, logId))));
        };
    }

    /** Rendert ein Template des Moduls {@code module}: Pfad muss {@code <modul>/…jte} sein. */
    void render(Context ctx, String module, String template, Object model) {
        if (template == null || !TEMPLATE.matcher(template).matches() || !template.startsWith(module + "/")) {
            throw new ModuleException("Modul '" + module + "': Template '" + template
                    + "' muss <modul>/….jte heißen und mit '" + module + "/' beginnen");
        }
        respond(ctx, template, model);
    }

    private void respond(Context ctx, String template, Object model) {
        Page page = page(ctx, null, !Negotiation.isFetch(ctx));
        String body = templates.render(template, params(page, model));
        // Ein fetch von app.js will nur das Fragment, ein normaler Aufruf die ganze Seite.
        String html = Negotiation.isFetch(ctx) ? body : layout(page, body);
        ctx.header("Cache-Control", "private, no-cache");
        ctx.header("Vary", "Accept, " + Negotiation.FETCH_HEADER);
        ctx.contentType("text/html; charset=utf-8").result(html);
    }

    private String layout(Page page, String body) {
        Map<String, Object> params = new HashMap<>();
        params.put("page", page);
        // Der Inhalt ist schon ein escaptes jte-Ergebnis und wird roh eingesetzt.
        params.put("content", (Content) out -> out.writeContent(body));
        return templates.render(LAYOUT, params);
    }

    private static Map<String, Object> params(Page page, Object model) {
        Map<String, Object> params = new HashMap<>();
        params.put("page", page);
        params.put("model", model);
        return params;
    }

    /**
     * Der Principal kommt nur aus dem Request-Attribut, das der Kernel nach dem LoadGuard setzt. Der Resolver läuft
     * hier nie: Fehlerseiten für 404 (unbekannter Pfad), 429 und 503 zeigen nur die öffentliche Navigation, so erreichen
     * unangemeldete Fluten die DB nicht.
     */
    private Page page(Context ctx, String title, boolean badges) {
        Optional<Principal> user = Http.principal(ctx);
        List<Page.NavLink> links = nav.stream()
                .filter(e -> visible(e.access(), user))
                .map(e -> new Page.NavLink(texts.get(texts.defaultLanguage(), e.textKey()), e.path(),
                        badges && user.isPresent() ? badge(e, user.get()) : null))
                .toList();
        return new Page(texts, tenantName, title == null ? tenantName : title, assets, links, ctx.path());
    }

    private static String badge(NavEntry e, Principal user) {
        if (e.badge() == null) {
            return null;
        }
        try {
            int n = e.badge().count(user.userId());
            return n <= 0 ? null : n > 99 ? "99+" : Integer.toString(n);
        } catch (Exception ex) {
            LOG.warn("Nav-Badge von Modul {} ({}) geworfen: {}", e.module(), e.path(), ex.getClass().getName());
            return null;
        }
    }

    /** Dieselbe Regel wie beim Zugriff auf die Route: PUBLIC immer, USER mit Principal, Rolle mit der Rolle, GUEST nur ohne Principal (nur für nav). */
    static boolean visible(Access access, Optional<Principal> principal) {
        return switch (access) {
            case Access.Public p -> true;
            case Access.User u -> principal.isPresent();
            case Access.Role r -> principal.isPresent() && r.allows(principal.get().roles());
            case Access.Guest g -> principal.isEmpty();
        };
    }
}
