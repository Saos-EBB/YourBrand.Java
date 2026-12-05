package yb.mod.demo;

import io.javalin.http.HandlerType;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import yb.kernel.http.Access;
import yb.kernel.http.ApiError;
import yb.kernel.http.Http;
import yb.kernel.http.Negotiation;
import yb.kernel.http.RouteClass;
import yb.kernel.jobs.RecurringJob;
import yb.kernel.module.Module;
import yb.kernel.module.ModuleContext;
import yb.kernel.web.Web;

import java.time.Duration;
import java.util.Map;
import java.util.Set;

/** Vorlage für neue Module: liest seinen Config-Block, registriert zwei Routen, WebSocket-Handler und Raum, einen Job. */
public final class DemoModule implements Module {

    private static final Logger LOG = LoggerFactory.getLogger(DemoModule.class);

    private static final int MAX_NAME = 50;

    @Override
    public String name() {
        return "demo";
    }

    @Override
    public void start(ModuleContext ctx) {
        String greeting = ctx.config().path("greeting").asText("hallo");
        LOG.info("{} sagt {}", ctx.moduleName(), greeting);

        ctx.route(HandlerType.GET, "/demo/hello", RouteClass.LIGHT, Access.PUBLIC,
                c -> c.json(Map.of("greeting", greeting)));
        // Ohne auth-Modul gibt es keinen Principal: diese Route antwortet dann mit 401.
        ctx.route(HandlerType.GET, "/demo/me", RouteClass.NORMAL, Access.USER,
                c -> c.json(Map.of("userId", Http.requirePrincipal(c).userId().toString())));

        // Vorlage für eine Seite mit Formular: ohne JS ein normaler POST mit ganzer Seite, mit app.js (data-post) nur
        // das Fragment, das #demo-target ersetzt. Ein POST braucht einen erlaubten Origin (der Kernel prüft CSRF).
        ctx.nav("demo.nav", "/demo", Access.PUBLIC, 100);
        ctx.route(HandlerType.GET, "/demo", RouteClass.NORMAL, Access.PUBLIC,
                c -> Web.render(c, "demo/page.jte", new DemoView(null)));
        ctx.route(HandlerType.POST, "/demo/greet", RouteClass.NORMAL, Access.PUBLIC, c -> {
            String raw = c.formParam("name");
            String name = raw == null ? "" : raw.strip();
            // Der Server zählt Code Points und entscheidet. maxlength im Browser zählt UTF-16-Einheiten (ein Emoji = 2),
            // ist also nur eine Hilfe und strenger als diese Prüfung.
            if (name.isEmpty() || name.codePointCount(0, name.length()) > MAX_NAME) {
                throw new ApiError(400, "demo.name_invalid");
            }
            Web.render(c, Negotiation.isFetch(c) ? "demo/greet.jte" : "demo/page.jte", new DemoView(name));
        });

        // Vorlage für WebSocket: ein Handler und ein Raum für jeden User. Echte Module leiten Räume aus der DB ab
        // (ctx.db().tx(user, …)) und speichern sie nie.
        ctx.ws("demo.echo", call -> call.reply("demo.echo", call.data()));
        ctx.rooms(user -> Set.of("demo:all"));

        // Vorlage für einen wiederkehrenden Job: läuft in einer eigenen tx unter der Rolle demo.
        ctx.job(RecurringJob.every("demo.tick", Duration.ofSeconds(60), c -> LOG.info("demo.tick")));
    }
}
