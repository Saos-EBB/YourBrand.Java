package yb.kernel;

import io.javalin.http.HandlerType;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import yb.kernel.http.Access;
import yb.kernel.http.Http;
import yb.kernel.http.Principal;
import yb.kernel.http.RouteClass;
import yb.kernel.module.Module;
import yb.kernel.module.ModuleContext;
import yb.kernel.module.ModuleException;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Modul-Routen mit Access-Prüfung. Der Resolver liest den User aus Test-Headern und existiert nur hier. */
class KernelRoutesTest extends PostgresTest {

    private static final UUID USER = UUID.randomUUID();

    private static Kernel kernel;
    private static HttpClient client;

    record M(String name, Consumer<ModuleContext> onStart) implements Module {
        @Override
        public void start(ModuleContext ctx) {
            onStart.accept(ctx);
        }
    }

    /** X-Test-User: UUID, X-Test-Roles: kommagetrennt. */
    static Optional<Principal> testPrincipal(io.javalin.http.Context ctx) {
        String user = ctx.header("X-Test-User");
        if (user == null) {
            return Optional.empty();
        }
        String roles = ctx.header("X-Test-Roles");
        return Optional.of(new Principal(UUID.fromString(user),
                roles == null ? Set.of() : Set.copyOf(Arrays.asList(roles.split(",")))));
    }

    @BeforeAll
    static void start() {
        Module auth = new M("testauth", ctx -> ctx.principalResolver(KernelRoutesTest::testPrincipal));
        Module app = new M("testapp", ctx -> {
            ctx.route(HandlerType.GET, "/t/public", RouteClass.LIGHT, Access.PUBLIC, c -> c.result("public"));
            ctx.route(HandlerType.GET, "/t/user", RouteClass.NORMAL, Access.USER,
                    c -> c.result(Http.requirePrincipal(c).userId().toString()));
            ctx.route(HandlerType.GET, "/t/admin", RouteClass.HEAVY, Access.role("admin"), c -> c.result("admin"));
        });
        kernel = Kernel.start(tenant("routes", List.of("testauth", "testapp")), secrets(), crypto(), List.of(auth, app));
        client = HttpClient.newHttpClient();
    }

    @AfterAll
    static void stop() {
        kernel.stop();
        client.close();
    }

    @Test
    void publicNeedsNoUser() throws Exception {
        HttpResponse<String> res = get("/t/public", null, null);
        assertEquals(200, res.statusCode());
        assertEquals("public", res.body());
    }

    @Test
    void userWithoutPrincipalIs401() throws Exception {
        assertProblem(get("/t/user", null, null), 401, "http.unauthorized");
    }

    @Test
    void userWithPrincipalPasses() throws Exception {
        HttpResponse<String> res = get("/t/user", USER, null);
        assertEquals(200, res.statusCode());
        assertEquals(USER.toString(), res.body());
    }

    @Test
    void roleWithoutPrincipalIs401() throws Exception {
        assertProblem(get("/t/admin", null, null), 401, "http.unauthorized");
    }

    @Test
    void roleWithWrongRoleIs403() throws Exception {
        assertProblem(get("/t/admin", USER, "editor"), 403, "http.forbidden");
        assertProblem(get("/t/admin", USER, null), 403, "http.forbidden");
    }

    @Test
    void ownerSatisfiesAdminButNotOtherRoles() throws Exception {
        assertEquals(200, get("/t/admin", USER, "owner").statusCode());
        assertProblem(get("/t/admin", USER, "editor,moderator"), 403, "http.forbidden");
        assertFalse(new Access.Role("owner").allows(java.util.Set.of("admin")));
        assertFalse(new Access.Role("editor").allows(java.util.Set.of("owner")));
        assertTrue(new Access.Role("admin").allows(java.util.Set.of("owner")));
    }

    @Test
    void roleWithRolePasses() throws Exception {
        HttpResponse<String> res = get("/t/admin", USER, "editor,admin");
        assertEquals(200, res.statusCode());
        assertEquals("admin", res.body());
    }

    @Test
    void duplicateRouteFailsStartAndNamesBothModules() {
        Module a = new M("dupa", ctx -> ctx.route(HandlerType.GET, "/x", RouteClass.LIGHT, Access.PUBLIC, c -> { }));
        Module b = new M("dupb", ctx -> ctx.route(HandlerType.GET, "/x", RouteClass.LIGHT, Access.PUBLIC, c -> { }));

        ModuleException e = assertThrows(ModuleException.class,
                () -> Kernel.start(tenant("dup", List.of("dupa", "dupb")), secrets(), crypto(), List.of(a, b)));
        assertTrue(e.getMessage().contains("GET /x ist doppelt: Module 'dupa' und 'dupb'"), e.getMessage());
    }

    @Test
    void secondResolverFailsStartAndNamesBothModules() {
        Module a = new M("resa", ctx -> ctx.principalResolver(c -> Optional.empty()));
        Module b = new M("resb", ctx -> ctx.principalResolver(c -> Optional.empty()));

        ModuleException e = assertThrows(ModuleException.class,
                () -> Kernel.start(tenant("res", List.of("resa", "resb")), secrets(), crypto(), List.of(a, b)));
        assertTrue(e.getMessage().contains("PrincipalResolver ist doppelt: Module 'resa' und 'resb'"), e.getMessage());
    }

    @Test
    void healthIsReserved() {
        Module m = new M("grabber", ctx -> ctx.route(HandlerType.POST, "/health", RouteClass.LIGHT, Access.PUBLIC, c -> { }));

        ModuleException e = assertThrows(ModuleException.class,
                () -> Kernel.start(tenant("reserved", List.of("grabber")), secrets(), crypto(), List.of(m)));
        assertTrue(e.getMessage().contains("/health ist für den Kernel reserviert"), e.getMessage());
    }

    @Test
    void pathMustStartWithSlash() {
        Module m = new M("slash", ctx -> ctx.route(HandlerType.GET, "x", RouteClass.LIGHT, Access.PUBLIC, c -> { }));

        ModuleException e = assertThrows(ModuleException.class,
                () -> Kernel.start(tenant("slash", List.of("slash")), secrets(), crypto(), List.of(m)));
        assertTrue(e.getMessage().contains("Pfad muss mit / beginnen"), e.getMessage());
    }

    @Test
    void nonHttpHandlerTypeIsRejected() {
        for (HandlerType type : List.of(HandlerType.BEFORE, HandlerType.AFTER, HandlerType.WEBSOCKET_BEFORE_UPGRADE)) {
            Module m = new M("hooker", ctx -> ctx.route(type, "/x", RouteClass.LIGHT, Access.PUBLIC, c -> { }));

            ModuleException e = assertThrows(ModuleException.class,
                    () -> Kernel.start(tenant("hook", List.of("hooker")), secrets(), crypto(), List.of(m)));
            assertTrue(e.getMessage().contains("ist keine HTTP-Methode"), e.getMessage());
        }
    }

    /** Sonst würde POST /health/ die Reservierung umgehen und /x neben /x/ den Duplikat-Check. */
    @Test
    void trailingOrDoubleSlashIsRejected() {
        for (String path : List.of("/health/", "/x/", "/a//b")) {
            Module m = new M("slashy", ctx -> ctx.route(HandlerType.POST, path, RouteClass.LIGHT, Access.PUBLIC, c -> { }));

            ModuleException e = assertThrows(ModuleException.class,
                    () -> Kernel.start(tenant("slashy", List.of("slashy")), secrets(), crypto(), List.of(m)), path);
            assertTrue(e.getMessage().contains("darf nicht auf / enden und kein // enthalten"), e.getMessage());
        }
    }

    @Test
    void registrationAfterStartFails() {
        AtomicReference<ModuleContext> saved = new AtomicReference<>();
        Module m = new M("late", saved::set);
        Kernel k = Kernel.start(tenant("late", List.of("late")), secrets(), crypto(), List.of(m));
        try {
            ModuleException route = assertThrows(ModuleException.class, () -> saved.get()
                    .route(HandlerType.GET, "/late", RouteClass.LIGHT, Access.PUBLIC, c -> { }));
            assertTrue(route.getMessage().contains("route() nach dem Start ist nicht erlaubt"), route.getMessage());

            ModuleException resolver = assertThrows(ModuleException.class,
                    () -> saved.get().principalResolver(c -> Optional.empty()));
            assertTrue(resolver.getMessage().contains("principalResolver() nach dem Start"), resolver.getMessage());
        } finally {
            k.stop();
        }
    }

    private static HttpResponse<String> get(String path, UUID user, String roles) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create("http://localhost:" + kernel.port() + path));
        if (user != null) {
            b.header("X-Test-User", user.toString());
        }
        if (roles != null) {
            b.header("X-Test-Roles", roles);
        }
        return client.send(b.build(), HttpResponse.BodyHandlers.ofString());
    }

    private static void assertProblem(HttpResponse<String> res, int status, String code) {
        assertEquals(status, res.statusCode());
        assertTrue(res.headers().firstValue("Content-Type").orElse("").startsWith("application/problem+json"));
        assertEquals("{\"type\":\"about:blank\",\"title\":\"" + title(code) + "\",\"status\":" + status + ",\"code\":\"" + code + "\"}",
                res.body());
    }
}
