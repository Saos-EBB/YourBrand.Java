package yb.kernel;

import io.javalin.http.HandlerType;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import yb.kernel.config.TenantConfig;
import yb.kernel.http.Access;
import yb.kernel.http.RouteClass;
import yb.kernel.module.Module;
import yb.kernel.module.ModuleContext;
import yb.kernel.web.Web;
import yb.kernel.web.WebRuntime;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.function.Consumer;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Modul-Templates über {@code Web.render}, im Dev-Modus ({@code http.devTemplates}) aus einem Quellordner in einem
 * Temp-Verzeichnis, damit Test-Templates nicht in den Prod-Build müssen. Die Kernel-Templates werden kopiert.
 */
public class WebTemplatesTest extends PostgresTest {

    /** Model der Test-Seite. Öffentlich, weil das generierte Template in einem anderen Paket liegt. */
    public record Msg(String text) {
    }

    private static final String PAGE = """
            @param yb.kernel.web.Page page
            @param yb.kernel.WebTemplatesTest.Msg model
            <p id="msg">${model.text()}</p><p id="hello">${page.t("webtest.hello")}</p>
            """;

    @TempDir
    static Path root;

    private static Kernel kernel;
    private static HttpClient client;
    private static Path pageTemplate;

    record M(String name, Consumer<ModuleContext> onStart) implements Module {
        @Override
        public void start(ModuleContext ctx) {
            onStart.accept(ctx);
        }
    }

    @BeforeAll
    static void start() throws IOException {
        copy(Path.of("src/main/jte"), root.resolve("kernel/src/main/jte"));
        Path dir = root.resolve("mod-webtest/src/main/jte/webtest");
        Files.createDirectories(dir);
        pageTemplate = dir.resolve("page.jte");
        write(pageTemplate, PAGE);
        System.setProperty(WebRuntime.DEV_ROOT_PROPERTY, root.toString());

        Module webtest = new M("webtest", ctx -> {
            ctx.route(HandlerType.GET, "/t/page", RouteClass.NORMAL, Access.PUBLIC,
                    c -> Web.render(c, "webtest/page.jte", new Msg(c.queryParam("x"))));
            ctx.route(HandlerType.GET, "/t/created", RouteClass.NORMAL, Access.PUBLIC, c -> {
                c.status(201);
                Web.render(c, "webtest/page.jte", new Msg("neu"));
            });
            ctx.route(HandlerType.GET, "/t/foreign", RouteClass.NORMAL, Access.PUBLIC,
                    c -> Web.render(c, "kernel/start.jte", null));
            ctx.route(HandlerType.GET, "/t/traversal", RouteClass.NORMAL, Access.PUBLIC,
                    c -> Web.render(c, "webtest/../kernel/start.jte", null));
        });
        TenantConfig base = tenant("webtemplates", List.of("webtest"));
        TenantConfig.Http h = base.http();
        TenantConfig dev = new TenantConfig(base.slug(), base.name(),
                new TenantConfig.Http(h.port(), h.maxRequestBytes(), h.limits(), h.allowedOrigins(), h.trustedProxies(), true),
                base.db(), base.jobs(), base.ws(), base.texts(), base.modules(), base.config());
        kernel = Kernel.start(dev, secrets(), crypto(), List.of(webtest));
        client = HttpClient.newHttpClient();
    }

    @AfterAll
    static void stop() {
        kernel.stop();
        client.close();
        System.clearProperty(WebRuntime.DEV_ROOT_PROPERTY);
    }

    @Test
    void rendersModuleTemplateInKernelLayout() throws Exception {
        HttpResponse<String> res = get("/t/page?x=hallo", false);

        assertEquals(200, res.statusCode());
        assertTrue(res.headers().firstValue("Content-Type").orElse("").startsWith("text/html"));
        assertTrue(res.body().contains("<!DOCTYPE html>"), res.body());
        assertTrue(res.body().contains("<main id=\"main\">"), res.body());
        assertTrue(res.body().contains("<p id=\"msg\">hallo</p>"), res.body());
        assertTrue(res.body().contains("<p id=\"hello\">Hallo Test</p>"), res.body());
        assertTrue(res.body().contains("/legal/imprint"), res.body());
    }

    @Test
    void escapesModelDataForHtml() throws Exception {
        String evil = "<script>alert(1)</script><img src=x onerror=\"alert(2)\">";
        HttpResponse<String> res = get("/t/page?x=" + URLEncoder.encode(evil, StandardCharsets.UTF_8), false);

        assertEquals(200, res.statusCode());
        assertFalse(res.body().contains("<script>alert(1)"), res.body());
        assertFalse(res.body().contains("<img src=x"), res.body());
        assertTrue(res.body().contains("&lt;script&gt;alert(1)&lt;/script&gt;"), res.body());
    }

    @Test
    void fetchRequestGetsFragmentWithoutLayout() throws Exception {
        HttpResponse<String> res = get("/t/page?x=teil", true);

        assertEquals(200, res.statusCode());
        assertTrue(res.body().contains("<p id=\"msg\">teil</p>"), res.body());
        assertFalse(res.body().contains("<html"), res.body());
        assertFalse(res.body().contains("<main"), res.body());
        assertTrue(res.headers().firstValue("Vary").orElse("").contains("X-Requested-With"));
    }

    @Test
    void statusSetByHandlerIsKept() throws Exception {
        assertEquals(201, get("/t/created", false).statusCode());
    }

    @Test
    void templateOfAnotherModuleIsRejected() throws Exception {
        for (String path : List.of("/t/foreign", "/t/traversal")) {
            HttpResponse<String> res = get(path, false);
            assertEquals(500, res.statusCode(), path);
            assertTrue(res.body().contains("\"code\":\"http.internal\""), res.body());
        }
    }

    /** Dev-Modus: eine geänderte Quelldatei wirkt ohne Neustart. */
    @Test
    void devModeReloadsChangedTemplate() throws Exception {
        assertTrue(get("/t/page?x=a", false).body().contains("<p id=\"msg\">a</p>"));

        write(pageTemplate, """
                @param yb.kernel.web.Page page
                @param yb.kernel.WebTemplatesTest.Msg model
                <p id="msg2">${model.text()}</p>
                """);
        Files.setLastModifiedTime(pageTemplate, java.nio.file.attribute.FileTime.fromMillis(System.currentTimeMillis() + 5000));

        try {
            assertTrue(get("/t/page?x=b", false).body().contains("<p id=\"msg2\">b</p>"));
        } finally {
            write(pageTemplate, PAGE);
            Files.setLastModifiedTime(pageTemplate, java.nio.file.attribute.FileTime.fromMillis(System.currentTimeMillis() + 10000));
        }
    }

    private static HttpResponse<String> get(String path, boolean fetch) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create("http://localhost:" + kernel.port() + path));
        if (fetch) {
            b.header("X-Requested-With", "fetch").header("Accept", "text/html");
        }
        return client.send(b.build(), HttpResponse.BodyHandlers.ofString());
    }

    private static void write(Path file, String content) throws IOException {
        Files.writeString(file, content, StandardCharsets.UTF_8);
    }

    private static void copy(Path from, Path to) throws IOException {
        try (Stream<Path> files = Files.walk(from)) {
            for (Path p : files.toList()) {
                Path target = to.resolve(from.relativize(p).toString());
                if (Files.isDirectory(p)) {
                    Files.createDirectories(target);
                } else {
                    Files.copy(p, target);
                }
            }
        }
    }
}
