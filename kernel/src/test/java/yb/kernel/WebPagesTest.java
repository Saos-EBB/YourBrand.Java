package yb.kernel;

import io.javalin.http.HandlerType;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import yb.kernel.http.Access;
import yb.kernel.http.ApiError;
import yb.kernel.http.HttpServer;
import yb.kernel.http.Principal;
import yb.kernel.http.RouteClass;
import yb.kernel.module.Module;
import yb.kernel.module.ModuleContext;
import yb.kernel.module.ModuleException;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.WebSocket;
import java.util.concurrent.TimeUnit;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Startseite, Navigation, Fehlerseiten, statische Dateien, CSRF und CSP in einem laufenden Kernel (Prod: vorübersetzte Templates). */
class WebPagesTest extends PostgresTest {

    private static final String BROWSER = "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8";
    private static final UUID USER = UUID.randomUUID();

    private static final java.util.Map<UUID, Integer> BADGES = new java.util.concurrent.ConcurrentHashMap<>();
    private static final AtomicInteger BADGE_CALLS = new AtomicInteger();
    private static final AtomicInteger RESOLVES = new AtomicInteger();
    private static Kernel kernel;
    private static HttpClient client;

    record M(String name, Consumer<ModuleContext> onStart) implements Module {
        @Override
        public void start(ModuleContext ctx) {
            onStart.accept(ctx);
        }
    }

    @BeforeAll
    static void start() {
        Module auth = new M("testauth", ctx -> ctx.principalResolver(c -> {
            RESOLVES.incrementAndGet();
            String user = c.header("X-Test-User");
            if (user == null) {
                return Optional.empty();
            }
            String roles = c.header("X-Test-Roles");
            return Optional.of(new Principal(UUID.fromString(user),
                    roles == null ? Set.of() : Set.copyOf(Arrays.asList(roles.split(",")))));
        }));
        Module nav = new M("webnav", ctx -> {
            ctx.nav("webnav.user", "/w/user", Access.USER, 20);
            ctx.nav("webnav.public", "/w/public", Access.PUBLIC, 10);
            ctx.nav("webnav.admin", "/w/admin", Access.role("admin"), 30);
            ctx.nav("webnav.guest", "/w/guest", Access.GUEST, 5);
            ctx.nav("webnav.badge", "/w/badge", Access.USER, 40, u -> {
                Integer n = BADGES.get(u);
                if (n == null) {
                    throw new IllegalStateException("badge kaputt");
                }
                BADGE_CALLS.incrementAndGet();
                return n;
            });
            ctx.route(HandlerType.GET, "/w/public", RouteClass.LIGHT, Access.PUBLIC, c -> c.result("public"));
            ctx.route(HandlerType.GET, "/w/user", RouteClass.LIGHT, Access.USER, c -> c.result("user"));
            ctx.route(HandlerType.GET, "/w/gone", RouteClass.LIGHT, Access.PUBLIC, c -> {
                throw new ApiError(404, "webnav.gone");
            });
            ctx.route(HandlerType.GET, "/w/boom", RouteClass.LIGHT, Access.PUBLIC, c -> {
                throw new IllegalStateException("geheimer-text-4711");
            });
            ctx.route(HandlerType.POST, "/w/post", RouteClass.LIGHT, Access.PUBLIC, c -> c.result("posted"));
            ctx.route(HandlerType.PUT, "/w/post", RouteClass.LIGHT, Access.PUBLIC, c -> c.result("put"));
            ctx.route(HandlerType.PATCH, "/w/post", RouteClass.LIGHT, Access.PUBLIC, c -> c.result("patch"));
            ctx.route(HandlerType.DELETE, "/w/post", RouteClass.LIGHT, Access.PUBLIC, c -> c.result("deleted"));
        });
        kernel = Kernel.start(tenant("webpages", List.of("testauth", "webnav")), secrets(), crypto(), List.of(auth, nav));
        client = HttpClient.newHttpClient();
    }

    @AfterAll
    static void stop() {
        kernel.stop();
        client.close();
    }

    // --- Startseite und Navigation ---

    @Test
    void startPageShowsTenantNameLayoutAndFooterLinks() throws Exception {
        HttpResponse<String> res = send(req("/").header("Accept", BROWSER));

        assertEquals(200, res.statusCode());
        assertTrue(res.headers().firstValue("Content-Type").orElse("").startsWith("text/html"));
        assertTrue(res.body().contains("Willkommen bei Test"), res.body());
        assertTrue(res.body().contains("<a href=\"/legal/imprint\">Impressum</a>"), res.body());
        assertTrue(res.body().contains("<a href=\"/legal/privacy\">Datenschutz</a>"), res.body());
        assertTrue(res.body().contains("<html lang=\"de\">"), res.body());
    }

    @Test
    void navShowsOnlyEntriesTheUserMaySee() throws Exception {
        String anonymous = send(req("/")).body();
        assertTrue(anonymous.contains("Öffentlich"), anonymous);
        assertFalse(anonymous.contains("Mein Bereich"), anonymous);
        assertFalse(anonymous.contains("Verwaltung"), anonymous);

        String user = send(req("/").header("X-Test-User", USER.toString())).body();
        assertTrue(user.contains("Mein Bereich"), user);
        assertFalse(user.contains("Verwaltung"), user);

        String admin = send(req("/").header("X-Test-User", USER.toString()).header("X-Test-Roles", "admin")).body();
        assertTrue(admin.contains("Verwaltung"), admin);
        String owner = send(req("/").header("X-Test-User", USER.toString()).header("X-Test-Roles", "owner")).body();
        assertTrue(owner.contains("Verwaltung"), owner);   // owner erfüllt Access.role("admin")
        // Reihenfolge nach order: öffentlich (10), Mein Bereich (20), Verwaltung (30)
        assertTrue(admin.indexOf("Öffentlich") < admin.indexOf("Mein Bereich"));
        assertTrue(admin.indexOf("Mein Bereich") < admin.indexOf("Verwaltung"));
    }

    @Test
    void navBadgeShowsCountOnlyForUserAboveZeroAndCapsAt99() throws Exception {
        UUID u = UUID.randomUUID();
        BADGES.put(u, 0);
        assertFalse(send(req("/").header("X-Test-User", u.toString())).body().contains("data-nav-badge"));

        BADGES.put(u, 7);
        String body = send(req("/").header("X-Test-User", u.toString())).body();
        assertTrue(body.contains("<span class=\"nav-badge\" data-nav-badge>7</span>"), body);
        assertTrue(body.indexOf("Posteingang") < body.indexOf("data-nav-badge"), body);

        BADGES.put(u, 99);
        assertTrue(send(req("/").header("X-Test-User", u.toString())).body().contains("data-nav-badge>99<"));
        BADGES.put(u, 100);
        assertTrue(send(req("/").header("X-Test-User", u.toString())).body().contains("data-nav-badge>99+<"));
    }

    @Test
    void navBadgeIsNotCalledForGuestsOrErrorPagesAndFailureOnlyDropsTheNumber() throws Exception {
        int before = BADGE_CALLS.get();
        assertFalse(send(req("/")).body().contains("data-nav-badge"));
        UUID u = UUID.randomUUID();
        BADGES.put(u, 5);
        String err = send(req("/nope").header("Accept", BROWSER).header("X-Test-User", u.toString())).body();
        assertFalse(err.contains("data-nav-badge"), err);
        assertEquals(before, BADGE_CALLS.get());

        UUID broken = UUID.randomUUID();   // nicht in BADGES: der Badge wirft
        HttpResponse<String> res = send(req("/").header("X-Test-User", broken.toString()));
        assertEquals(200, res.statusCode());
        assertTrue(res.body().contains("Posteingang"), res.body());
        assertFalse(res.body().contains("data-nav-badge"), res.body());
    }

    @Test
    void navBadgeIsNotComputedForFetchFragments() throws Exception {
        UUID u = UUID.randomUUID();
        BADGES.put(u, 3);
        int before = BADGE_CALLS.get();
        HttpResponse<String> res = send(req("/").header("X-Test-User", u.toString()).header("X-Requested-With", "fetch"));
        assertEquals(200, res.statusCode());
        assertFalse(res.body().contains("data-nav-badge"), res.body());
        assertEquals(before, BADGE_CALLS.get());
        assertTrue(send(req("/").header("X-Test-User", u.toString())).body().contains("data-nav-badge>3<"));
        assertEquals(before + 1, BADGE_CALLS.get());
    }

    @Test
    void guestNavEntryIsVisibleOnlyWithoutPrincipal() throws Exception {
        String anonymous = send(req("/")).body();
        assertTrue(anonymous.contains("href=\"/w/guest\""), anonymous);
        // Fehlerseiten rufen den Resolver nie auf, zeigen also immer die Gast-Navigation.
        assertTrue(send(req("/nope").header("Accept", BROWSER)).body().contains("href=\"/w/guest\""));

        String user = send(req("/").header("X-Test-User", USER.toString())).body();
        assertFalse(user.contains("href=\"/w/guest\""), user);
        String admin = send(req("/").header("X-Test-User", USER.toString()).header("X-Test-Roles", "admin")).body();
        assertFalse(admin.contains("href=\"/w/guest\""), admin);
    }

    @Test
    void guestAccessOnRouteFailsStart() {
        for (HandlerType t : List.of(HandlerType.GET, HandlerType.POST)) {
            Module m = new M("guestroute", ctx -> ctx.route(t, "/g", RouteClass.LIGHT, Access.GUEST, c -> c.result("x")));
            ModuleException e = assertThrows(ModuleException.class,
                    () -> Kernel.start(tenant("guestroute", List.of("guestroute")), secrets(), crypto(), List.of(m)));
            assertTrue(e.getMessage().contains("Access.GUEST gilt nur für ctx.nav"), e.getMessage());
            assertTrue(e.getMessage().contains("guestroute"), e.getMessage());
        }
    }

    @Test
    void layoutLoadsOnlyOwnScriptsAndStylesWithHash() throws Exception {
        String body = send(req("/")).body();

        assertTrue(body.matches("(?s).*<script src=\"/static/kernel/app\\.js\\?v=[0-9a-f]{12}\" defer></script>.*"), body);
        assertTrue(body.matches("(?s).*href=\"/static/kernel/base\\.css\\?v=[0-9a-f]{12}\".*"), body);
        assertTrue(body.matches("(?s).*href=\"/static/kernel/theme\\.css\\?v=[0-9a-f]{12}\".*"), body);
        // kein Inline-JS oder -Style
        assertFalse(body.matches("(?s).*<script(?![^>]*\\bsrc=)[^>]*>.*"), body);
        assertFalse(body.contains("style="), body);
    }

    @Test
    void invalidNavRegistrationFailsStart() {
        Module foreignKey = new M("navkey", ctx -> ctx.nav("other.key", "/x", Access.PUBLIC, 1));
        ModuleException e = assertThrows(ModuleException.class,
                () -> Kernel.start(tenant("navkey", List.of("navkey")), secrets(), crypto(), List.of(foreignKey)));
        assertTrue(e.getMessage().contains("nav-Text-Key muss mit 'navkey.' beginnen"), e.getMessage());

        for (String path : List.of("http://evil.example/", "//evil.example/x", "//x", "/a//b", "/.", "/..", "/a/./b",
                "/a/../b", "/x/", "x", "/a b", "/a?x=1")) {
            Module badPath = new M("navpath", ctx -> ctx.nav("navpath.x", path, Access.PUBLIC, 1));
            e = assertThrows(ModuleException.class,
                    () -> Kernel.start(tenant("navpath", List.of("navpath")), secrets(), crypto(), List.of(badPath)), path);
            assertTrue(e.getMessage().contains("nav-Pfad"), path + ": " + e.getMessage());
        }
    }

    @Test
    void validNavPathsAreAccepted() {
        for (String path : List.of("/", "/a", "/a/b-c/d_e.f~g")) {
            Module m = new M("navok", ctx -> ctx.nav("navok.x", path, Access.PUBLIC, 1));
            Kernel.start(tenant("navok", List.of("navok")), secrets(), crypto(), List.of(m)).stop();
        }
    }

    @Test
    void rootAndStaticPathsAreReserved() {
        for (String path : List.of("/", "/static/x", "/static")) {
            Module m = new M("grab", ctx -> ctx.route(HandlerType.GET, path, RouteClass.LIGHT, Access.PUBLIC, c -> { }));
            ModuleException e = assertThrows(ModuleException.class,
                    () -> Kernel.start(tenant("grab", List.of("grab")), secrets(), crypto(), List.of(m)), path);
            assertTrue(e.getMessage().contains("ist für den Kernel reserviert"), e.getMessage());
        }
    }

    // --- Fehlerseiten ---

    @Test
    void browserGetsHtmlErrorPage() throws Exception {
        HttpResponse<String> res = send(req("/w/gone").header("Accept", BROWSER));

        assertEquals(404, res.statusCode());
        assertTrue(res.headers().firstValue("Content-Type").orElse("").startsWith("text/html"));
        assertTrue(res.body().contains("<h1>404 webnav.gone</h1>"), res.body());
        assertTrue(res.body().contains("Zur Startseite"), res.body());

        HttpResponse<String> unknown = send(req("/gibtsnicht").header("Accept", BROWSER));
        assertEquals(404, unknown.statusCode());
        assertTrue(unknown.body().contains("<h1>404 Nicht gefunden.</h1>"), unknown.body());
    }

    @Test
    void htmlErrorPageForInternalErrorShowsLogIdButNoDetails() throws Exception {
        HttpResponse<String> res = send(req("/w/boom").header("Accept", BROWSER));

        assertEquals(500, res.statusCode());
        assertTrue(res.body().matches("(?s).*<code>[0-9a-f-]{36}</code>.*"), res.body());
        assertFalse(res.body().contains("geheimer-text-4711"), res.body());
        assertFalse(res.body().contains("IllegalStateException"), res.body());
    }

    @Test
    void unauthorizedBrowserGetsHtmlWithStatus401() throws Exception {
        HttpResponse<String> res = send(req("/w/user").header("Accept", BROWSER));

        assertEquals(401, res.statusCode());
        assertTrue(res.body().contains("<h1>401 Bitte melde dich an.</h1>"), res.body());
    }

    @Test
    void jsonFetchAndPlainClientsGetProblemJson() throws Exception {
        for (String accept : new String[] {null, "*/*", "application/json", "application/json, text/html;q=0.5",
                "text/html;q=0.5, application/json", "text/html;q=0"}) {
            HttpRequest.Builder b = req("/w/gone");
            if (accept != null) {
                b.header("Accept", accept);
            }
            assertProblem(send(b), 404, "webnav.gone", "Accept: " + accept);
        }
        // fetch von app.js: Accept text/html, aber mit Marker-Header: nie eine Fehlerseite
        assertProblem(send(req("/w/gone").header("Accept", "text/html").header("X-Requested-With", "fetch")), 404,
                "webnav.gone", "fetch");
    }

    // --- Statische Dateien ---

    @Test
    void servesAssetsWithTypeAndCacheHeaders() throws Exception {
        String page = send(req("/")).body();
        Matcher m = Pattern.compile("/static/kernel/app\\.js\\?v=([0-9a-f]{12})").matcher(page);
        assertTrue(m.find(), page);
        String hash = m.group(1);

        HttpResponse<String> js = send(req("/static/kernel/app.js?v=" + hash));
        assertEquals(200, js.statusCode());
        assertEquals("text/javascript; charset=utf-8", js.headers().firstValue("Content-Type").orElse(""));
        assertEquals("public, max-age=31536000, immutable", js.headers().firstValue("Cache-Control").orElse(""));
        assertEquals("nosniff", js.headers().firstValue("X-Content-Type-Options").orElse(""));
        assertTrue(js.body().contains("data-target") || js.body().contains("dataset.target"));

        assertEquals("no-cache", send(req("/static/kernel/app.js")).headers().firstValue("Cache-Control").orElse(""));
        assertEquals("no-cache", send(req("/static/kernel/app.js?v=deadbeef0000")).headers().firstValue("Cache-Control").orElse(""));

        HttpResponse<String> css = send(req("/static/kernel/base.css"));
        assertEquals(200, css.statusCode());
        assertEquals("text/css; charset=utf-8", css.headers().firstValue("Content-Type").orElse(""));
    }

    @Test
    void themeCssComesFromTenantDefaults() throws Exception {
        HttpResponse<String> res = send(req("/static/kernel/theme.css"));

        assertEquals(200, res.statusCode());
        assertEquals("text/css; charset=utf-8", res.headers().firstValue("Content-Type").orElse(""));
        assertTrue(res.body().contains("--primary: #FF5FC8;"), res.body());
        assertTrue(res.body().contains("--bg: #141218;"), res.body());
        assertTrue(res.body().contains("--text: #F3EBF6;"), res.body());
    }

    @Test
    void traversalDirectoriesAndUnknownFilesAre404() throws Exception {
        for (String path : List.of(
                "/static/kernel/..%2f..%2fapp.js", "/static/kernel/%2e%2e/%2e%2e/app.js", "/static/kernel/%2e%2e%2fkernel/app.js",
                "/static/kernel/../kernel/app.js", "/static/%2e%2e/kernel/app.js", "/static/kernel/", "/static/kernel",
                "/static/", "/static/nomodule/app.js", "/static/kernel/gibtsnicht.js", "/static/kernel/app.js%00.png",
                "/static/kernel/a%5Cb.js", "/static/texts/kernel/de.properties", "/static/META-INF/MANIFEST.MF")) {
            HttpResponse<String> res = send(req(path));
            assertTrue(res.statusCode() == 404 || res.statusCode() == 400, path + " -> " + res.statusCode());
            assertFalse(res.body().contains("data-target"), path);
        }
        // die genauen 404 für die, die Jetty durchlässt
        assertProblem(send(req("/static/kernel/")), 404, "http.not_found", "dir");
        assertProblem(send(req("/static/kernel/gibtsnicht.js")), 404, "http.not_found", "missing");
        assertProblem(send(req("/static/kernel/%2e%2e%2fapp.js")), 404, "http.not_found", "encoded");
    }

    @Test
    void errorPageTitleHasStatusTitleAndTenant() throws Exception {
        String body = send(req("/gibtsnicht").header("Accept", BROWSER)).body();

        assertTrue(body.contains("<title>404 – Nicht gefunden. – Test</title>"), body);
        assertTrue(send(req("/")).body().contains("<title>Test</title>"));
    }

    @Test
    void errorResponsesAreVariedAndNotCached() throws Exception {
        for (String accept : new String[] {BROWSER, "application/json"}) {
            for (String path : List.of("/w/gone", "/gibtsnicht", "/w/boom")) {
                HttpResponse<String> res = send(req(path).header("Accept", accept));
                assertEquals("Accept, X-Requested-With", res.headers().firstValue("Vary").orElse(null), path + " " + accept);
                assertEquals("private, no-store", res.headers().firstValue("Cache-Control").orElse(null), path + " " + accept);
            }
        }
        assertTrue(send(req("/")).headers().firstValue("Vary").orElse("").contains("Accept"));
    }

    @Test
    void resolverRunsOnceForStartPageButNeverForUnmatchedErrorPages() throws Exception {
        int before = RESOLVES.get();
        send(req("/").header("X-Test-User", USER.toString()));
        assertEquals(before + 1, RESOLVES.get(), "Startseite: genau ein Resolver-Aufruf, unter dem LoadGuard");

        before = RESOLVES.get();
        for (int i = 0; i < 5; i++) {
            assertEquals(404, send(req("/gibtsnicht" + i).header("Accept", BROWSER).header("X-Test-User", USER.toString())).statusCode());
            assertEquals(404, send(req("/static/kernel/nix.js").header("Accept", BROWSER)).statusCode());
        }
        assertEquals(before, RESOLVES.get(), "unbekannte Pfade lösen den Resolver nie aus");
    }

    @Test
    void unmatchedErrorPageShowsOnlyPublicNav() throws Exception {
        String body = send(req("/gibtsnicht").header("Accept", BROWSER).header("X-Test-User", USER.toString())).body();

        assertTrue(body.contains("Öffentlich"), body);
        assertFalse(body.contains("Mein Bereich"), body);
    }

    @Test
    void appJsGuardsAreInPlace() throws Exception {
        String js = send(req("/static/kernel/app.js")).body();

        assertTrue(js.lines().count() <= 70, "app.js zu lang: " + js.lines().count());
        for (String needed : new String[] {"AbortController", "formaction", "formmethod", "URLSearchParams", "sameOrigin",
                "textContent", "AbortError"}) {
            assertTrue(js.contains(needed), needed);
        }
        // kein automatisches Wiederholen und kein Navigieren per Skript
        assertFalse(js.contains("form.submit("), js);
        assertFalse(js.contains("location.assign"), js);
        assertFalse(js.contains("eval("), js);
        assertFalse(js.contains("innerHTML"), js);
    }

    // --- CSP und Security-Header ---

    @Test
    void cspAndSecurityHeadersOnPagesErrorsAndAssets() throws Exception {
        for (String path : List.of("/", "/w/gone", "/gibtsnicht", "/static/kernel/app.js", "/health", "/w/public")) {
            HttpResponse<String> res = send(req(path).header("Accept", BROWSER));
            assertEquals("default-src 'self'; script-src 'self'; style-src 'self'; img-src 'self' blob: data:; "
                    + "media-src 'self' blob:; connect-src 'self'; frame-ancestors 'none'; base-uri 'self'; "
                    + "form-action 'self'; object-src 'none'",
                    res.headers().firstValue("Content-Security-Policy").orElse(null), path);
            assertEquals(HttpServer.CSP, res.headers().firstValue("Content-Security-Policy").orElse(null), path);
            assertEquals("nosniff", res.headers().firstValue("X-Content-Type-Options").orElse(null), path);
            assertEquals("DENY", res.headers().firstValue("X-Frame-Options").orElse(null), path);
            assertEquals("no-referrer", res.headers().firstValue("Referrer-Policy").orElse(null), path);
        }
    }

    // --- CSRF ---

    @Test
    void writingRequestWithoutOriginIs403() throws Exception {
        for (String method : List.of("POST", "PUT", "PATCH", "DELETE")) {
            assertProblem(send(write(method, null, null)), 403, "http.csrf", method);
        }
    }

    @Test
    void writingRequestWithForeignOriginIs403() throws Exception {
        for (String origin : List.of("https://evil.example", "null", ORIGIN + ".evil.example", ORIGIN + "/", "http://app.yb.example")) {
            assertProblem(send(write("POST", origin, null)), 403, "http.csrf", origin);
        }
        // Sec-Fetch-Site hilft nicht, wenn Origin da und falsch ist
        assertProblem(send(write("POST", "https://evil.example", "same-origin")), 403, "http.csrf", "origin wins");
    }

    @Test
    void writingRequestWithAllowedOriginPasses() throws Exception {
        assertEquals("posted", send(write("POST", ORIGIN, null)).body());
        assertEquals("put", send(write("PUT", ORIGIN, null)).body());
        assertEquals("patch", send(write("PATCH", ORIGIN, null)).body());
        assertEquals("deleted", send(write("DELETE", ORIGIN, null)).body());
    }

    @Test
    void originNullCountsAsMissing() throws Exception {
        // Chromium sendet bei Referrer-Policy no-referrer für Formulare Origin: null
        assertEquals("posted", send(write("POST", "null", "same-origin")).body());
        assertEquals("deleted", send(write("DELETE", "null", "same-origin")).body());
        // Browser senden "null" immer klein, andere Schreibweisen gelten als fremder Origin
        assertProblem(send(write("POST", "Null", "same-origin")), 403, "http.csrf", "Null");
        for (String site : List.of("cross-site", "same-site", "none")) {
            assertProblem(send(write("POST", "null", site)), 403, "http.csrf", site);
        }
        assertProblem(send(write("POST", "null", null)), 403, "http.csrf", "null ohne Sec-Fetch-Site");
    }

    @Test
    void secFetchSiteSameOriginWithoutOriginPasses() throws Exception {
        assertEquals("posted", send(write("POST", null, "same-origin")).body());
        assertProblem(send(write("POST", null, "cross-site")), 403, "http.csrf", "cross-site");
        assertProblem(send(write("POST", null, "same-site")), 403, "http.csrf", "same-site");
        assertProblem(send(write("POST", null, "none")), 403, "http.csrf", "none");
    }

    @Test
    void csrfRejectionAsBrowserGetsHtmlPage() throws Exception {
        HttpResponse<String> res = send(write("POST", "https://evil.example", null).header("Accept", BROWSER));

        assertEquals(403, res.statusCode());
        assertTrue(res.body().contains("<h1>403 "), res.body());
    }

    @Test
    void readingRequestsNeverNeedAnOrigin() throws Exception {
        assertEquals(200, send(req("/w/public").header("Origin", "https://evil.example")).statusCode());
        assertEquals(200, send(req("/health")).statusCode());
    }

    /** Das Upgrade ist ein GET: der CSRF-Handler greift nicht, nur die Origin-Prüfung von /ws selbst. */
    @Test
    void webSocketUpgradeIsNotAffectedByCsrfCheck() throws Exception {
        WebSocket ws = client.newWebSocketBuilder().header("Origin", ORIGIN).header("X-Test-User", USER.toString())
                .buildAsync(URI.create("ws://localhost:" + kernel.port() + "/ws"), new WebSocket.Listener() { })
                .get(10, TimeUnit.SECONDS);
        ws.sendClose(WebSocket.NORMAL_CLOSURE, "ok").get(10, TimeUnit.SECONDS);
    }

    // --- Hilfen ---

    private static HttpRequest.Builder req(String path) {
        return HttpRequest.newBuilder(URI.create("http://localhost:" + kernel.port() + path));
    }

    private static HttpRequest.Builder write(String method, String origin, String secFetchSite) {
        HttpRequest.Builder b = req("/w/post").method(method, HttpRequest.BodyPublishers.ofString("x"));
        if (origin != null) {
            b.header("Origin", origin);
        }
        if (secFetchSite != null) {
            b.header("Sec-Fetch-Site", secFetchSite);
        }
        return b;
    }

    private static HttpResponse<String> send(HttpRequest.Builder b) throws Exception {
        HttpResponse<String> res = client.send(b.build(), HttpResponse.BodyHandlers.ofString());
        assertNotNull(res);
        return res;
    }

    private static void assertProblem(HttpResponse<String> res, int status, String code, String what) {
        assertEquals(status, res.statusCode(), what);
        assertTrue(res.headers().firstValue("Content-Type").orElse("").startsWith("application/problem+json"), what);
        assertTrue(res.body().contains("\"code\":\"" + code + "\""), what + ": " + res.body());
    }
}
