package yb.kernel.http;

import io.javalin.config.RoutesConfig;
import io.javalin.http.Context;
import io.javalin.http.Handler;
import io.javalin.http.HandlerType;
import yb.kernel.config.TenantConfig;
import yb.kernel.module.ModuleException;

import java.util.ArrayList;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.Semaphore;

/**
 * Sammelt Routen und den PrincipalResolver der Module, während sie starten, und prüft die Regeln.
 * Danach hängt {@link #install} jede Route eingewickelt in Javalin ein: LoadGuard → Principal → Access → Handler.
 * Der LoadGuard kommt zuerst, damit Überlast keine Arbeit im Resolver (später DB) mehr auslöst.
 */
public final class ModuleRoutes {

    /** Obergrenze für das Limit einer Upload-Route: 4 GiB. */
    public static final long MAX_UPLOAD_BYTES = 4L * 1024 * 1024 * 1024;
    public static final String HEALTH = "/health";
    /** Der WebSocket-Endpunkt des Kernels, siehe {@code WebSockets}. */
    public static final String WS = "/ws";

    private static final java.util.regex.Pattern NAV_PATH = java.util.regex.Pattern.compile("^/([A-Za-z0-9._~-]+(/[A-Za-z0-9._~-]+)*)?$");

    private record Route(String module, HandlerType method, String path, RouteClass routeClass, Access access,
                         Handler handler, long uploadMax) {
    }

    private final List<Route> routes = new ArrayList<>();
    private final List<NavEntry> navEntries = new ArrayList<>();
    private final Map<String, String> owners = new HashMap<>();
    private String resolverModule;
    private volatile PrincipalResolver resolver;
    private boolean installed;
    private volatile long maxRequestBytes;

    public void add(String module, HandlerType method, String path, RouteClass routeClass, Access access,
                    Handler handler) {
        add(module, method, path, routeClass, access, handler, 0);
    }

    /** POST-Route mit eigenem Body-Limit, siehe {@code ModuleContext.upload}. */
    public void addUpload(String module, String path, RouteClass routeClass, Access access, long maxBytes,
                          UploadHandler handler) {
        Objects.requireNonNull(handler, "handler");
        if (maxBytes < 1 || maxBytes > MAX_UPLOAD_BYTES) {
            throw new ModuleException("Modul '" + module + "': maxBytes muss zwischen 1 und " + MAX_UPLOAD_BYTES
                    + " liegen, ist " + maxBytes);
        }
        add(module, HandlerType.POST, path, routeClass, access, ctx -> handler.handle(ctx, ctx.bodyInputStream()),
                maxBytes);
    }

    /** Das größte Upload-Limit aller Routen, 0 ohne Upload-Route. Javalins globales Limit richtet sich danach. */
    public synchronized long maxUploadBytes() {
        return routes.stream().mapToLong(Route::uploadMax).max().orElse(0);
    }

    private synchronized void add(String module, HandlerType method, String path, RouteClass routeClass, Access access,
                                  Handler handler, long uploadMax) {
        requireNotInstalled(module, uploadMax > 0 ? "upload()" : "route()");
        Objects.requireNonNull(method, "method");
        Objects.requireNonNull(routeClass, "routeClass");
        Objects.requireNonNull(access, "access");
        Objects.requireNonNull(handler, "handler");
        if (access instanceof Access.Guest) {
            throw new ModuleException("Modul '" + module + "': Access.GUEST gilt nur für ctx.nav, nicht für die Route "
                    + method.name() + " " + path);
        }
        if (!method.isHttpMethod()) {
            throw new ModuleException("Modul '" + module + "': " + method.name()
                    + " ist keine HTTP-Methode, Module registrieren nur Routen");
        }
        if (path == null || !path.startsWith("/")) {
            throw new ModuleException("Modul '" + module + "': Pfad muss mit / beginnen, ist '" + path + "'");
        }
        // Javalin kann / am Ende und // ignorieren. Solche Pfade würden den Text-Vergleich unten umgehen.
        if ((path.length() > 1 && path.endsWith("/")) || path.contains("//")) {
            throw new ModuleException("Modul '" + module + "': Pfad darf nicht auf / enden und kein // enthalten, ist '"
                    + path + "'");
        }
        if (path.equals(HEALTH) || path.equals(WS) || path.equals("/") || path.equals("/static")
                || path.startsWith("/static/")) {
            throw new ModuleException("Modul '" + module + "': " + path + " ist für den Kernel reserviert");
        }
        String key = method.name() + " " + path;
        String owner = owners.putIfAbsent(key, module);
        if (owner != null) {
            throw new ModuleException("Route " + key + " ist doppelt: Module '" + owner + "' und '" + module + "'");
        }
        routes.add(new Route(module, method, path, routeClass, access, handler, uploadMax));
    }

    /** Meldet einen Navigationseintrag an. Der Text-Key gehört dem Modul, der Pfad ist ein einfacher absoluter Pfad. */
    public synchronized void nav(String module, String textKey, String path, Access access, int order) {
        nav(module, textKey, path, access, order, null);
    }

    /** Wie {@link #nav(String, String, String, Access, int)}, mit einer Zahl hinter dem Text ({@code badge} darf null sein). */
    public synchronized void nav(String module, String textKey, String path, Access access, int order,
                                 yb.kernel.web.NavBadge badge) {
        requireNotInstalled(module, "nav()");
        Objects.requireNonNull(access, "access");
        if (textKey == null || !textKey.startsWith(module + ".")) {
            throw new ModuleException("Modul '" + module + "': nav-Text-Key muss mit '" + module + ".' beginnen, ist '"
                    + textKey + "'");
        }
        if (path == null || !NAV_PATH.matcher(path).matches() || java.util.Arrays.asList(path.split("/")).stream()
                .anyMatch(s -> s.equals(".") || s.equals(".."))) {
            throw new ModuleException("Modul '" + module + "': nav-Pfad muss auf " + NAV_PATH.pattern()
                    + " passen, ist '" + path + "'");
        }
        navEntries.add(new NavEntry(module, textKey, path, access, order, badge));
    }

    /** Die angemeldeten Navigationseinträge, nach {@code order} und dann Anmeldereihenfolge sortiert. */
    public synchronized List<NavEntry> navEntries() {
        return navEntries.stream().sorted(java.util.Comparator.comparingInt(NavEntry::order)).toList();
    }

    /**
     * Eine Route des Kernels selbst (Startseite): wie Modul-Routen mit LoadGuard, Principal und Access, aber ohne die
     * Reservierungsprüfung. Nur vor {@link #install}.
     */
    public synchronized void kernelRoute(String path, RouteClass routeClass, Access access, Handler handler) {
        requireNotInstalled("kernel", "kernelRoute()");
        routes.add(new Route("kernel", HandlerType.GET, path, routeClass, access, handler, 0));
    }

    public synchronized void principalResolver(String module, PrincipalResolver r) {
        requireNotInstalled(module, "principalResolver()");
        Objects.requireNonNull(r, "resolver");
        if (resolver != null) {
            throw new ModuleException("PrincipalResolver ist doppelt: Module '" + resolverModule + "' und '" + module + "'");
        }
        resolverModule = module;
        resolver = r;
    }

    /**
     * Hängt die Routen ein. Pro {@link RouteClass} eine Semaphore mit der Größe aus {@code limits}.
     * {@code maxRequestBytes}: Limit für Content-Length bei Routen ohne eigenes Upload-Limit.
     */
    public void install(RoutesConfig config, TenantConfig.Limits limits, long maxRequestBytes) {
        this.maxRequestBytes = maxRequestBytes;
        List<Route> snapshot;
        synchronized (this) {
            installed = true;
            snapshot = List.copyOf(routes);
        }
        Map<RouteClass, Semaphore> guards = new EnumMap<>(RouteClass.class);
        guards.put(RouteClass.LIGHT, new Semaphore(limits.light()));
        guards.put(RouteClass.NORMAL, new Semaphore(limits.normal()));
        guards.put(RouteClass.HEAVY, new Semaphore(limits.heavy()));
        for (Route r : snapshot) {
            Semaphore guard = guards.get(r.routeClass());
            config.addHttpHandler(r.method(), r.path(), ctx -> guarded(guard, r, ctx));
        }
    }

    /** Nach dem Start (HTTP läuft schon) würde eine neue Route still ignoriert. Deshalb ein Fehler. */
    private void requireNotInstalled(String module, String call) {
        if (installed) {
            throw new ModuleException("Modul '" + module + "': " + call + " nach dem Start ist nicht erlaubt, nur in start(ctx)");
        }
    }

    /** LoadGuard: ohne Warten. Ist die Lastklasse voll, sofort 503 mit Retry-After. */
    private void guarded(Semaphore guard, Route r, Context ctx) throws Exception {
        if (!guard.tryAcquire()) {
            ctx.header("Retry-After", "1");
            throw new ApiError(503, "http.overloaded");
        }
        try {
            handle(r, ctx);
        } finally {
            guard.release();
        }
    }

    /** Der Principal des Requests über den Resolver, leer ohne Resolver. Auch für das WebSocket-Upgrade. */
    public Optional<Principal> principal(Context ctx) {
        PrincipalResolver r = resolver;
        return r == null ? Optional.empty() : r.resolve(ctx);
    }

    private void handle(Route r, Context ctx) throws Exception {
        checkBodySize(r, ctx);
        ctx.attribute(Http.MODULE, r.module());
        principal(ctx).ifPresent(p -> ctx.attribute(Http.PRINCIPAL, p));
        checkAccess(r.access(), Http.principal(ctx));
        r.handler().handle(ctx);
        // Ein Handler kann den Abbruch des Streams fangen. Wurde das Limit überschritten, gilt trotzdem 413.
        if (ctx.req().getAttribute(BodyLimitFilter.LIMIT) instanceof BodyLimitFilter.Limit l && l.exceeded) {
            throw new ApiError(413, "http.too_large");
        }
    }

    /**
     * Content-Length gegen das Limit der Route, vor dem Lesen. Upload: fehlt sie (chunked), 413. Das Lesen selbst
     * begrenzt {@code BodyLimitFilter}, auch wenn Content-Length fehlt oder lügt.
     */
    private void checkBodySize(Route r, Context ctx) {
        long len = ctx.req().getContentLengthLong();
        if (r.uploadMax() > 0) {
            if (len < 0 || len > r.uploadMax()) {
                throw new ApiError(413, "http.too_large");
            }
            Object limit = ctx.req().getAttribute(BodyLimitFilter.LIMIT);
            if (limit instanceof BodyLimitFilter.Limit l) {
                l.max = r.uploadMax();
            }
        } else if (len > maxRequestBytes || (len < 0 && (ctx.req().getHeader("Transfer-Encoding") != null
                || isFormOrMultipart(ctx.req().getContentType())))) {
            // Ohne Länge: Form- und Multipart-Parsing von Jetty läuft am Filter vorbei, also gar nicht erst.
            // HTTP/2 hat kein Transfer-Encoding, deshalb zusätzlich über den Content-Type.
            throw new ApiError(413, "http.too_large");
        }
    }

    private static boolean isFormOrMultipart(String contentType) {
        if (contentType == null) {
            return false;
        }
        String ct = contentType.strip().toLowerCase(Locale.ROOT);
        return ct.startsWith("multipart/") || ct.startsWith("application/x-www-form-urlencoded");
    }

    private static void checkAccess(Access access, Optional<Principal> principal) {
        switch (access) {
            case Access.Public p -> {
            }
            case Access.User u -> {
                if (principal.isEmpty()) {
                    throw new ApiError(401, "http.unauthorized");
                }
            }
            case Access.Role role -> {
                if (principal.isEmpty()) {
                    throw new ApiError(401, "http.unauthorized");
                }
                if (!role.allows(principal.get().roles())) {
                    throw new ApiError(403, "http.forbidden");
                }
            }
            // Nicht erreichbar: add() lehnt GUEST für Routen ab. Sicherheitshalber kein Zugriff.
            case Access.Guest g -> throw new ApiError(403, "http.forbidden");
        }
    }
}
