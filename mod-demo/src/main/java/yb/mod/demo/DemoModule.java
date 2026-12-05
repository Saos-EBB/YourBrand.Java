package yb.mod.demo;

import io.javalin.http.HandlerType;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import yb.kernel.http.Access;
import yb.kernel.http.Http;
import yb.kernel.http.RouteClass;
import yb.kernel.jobs.RecurringJob;
import yb.kernel.module.Module;
import yb.kernel.module.ModuleContext;

import java.time.Duration;
import java.util.Map;
import java.util.Set;

/** Vorlage für neue Module: liest seinen Config-Block, registriert zwei Routen, WebSocket-Handler und Raum, einen Job. */
public final class DemoModule implements Module {

    private static final Logger LOG = LoggerFactory.getLogger(DemoModule.class);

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

        // Vorlage für WebSocket: ein Handler und ein Raum für jeden User. Echte Module leiten Räume aus der DB ab
        // (ctx.db().tx(user, …)) und speichern sie nie.
        ctx.ws("demo.echo", call -> call.reply("demo.echo", call.data()));
        ctx.rooms(user -> Set.of("demo:all"));

        // Vorlage für einen wiederkehrenden Job: läuft in einer eigenen tx unter der Rolle demo.
        ctx.job(RecurringJob.every("demo.tick", Duration.ofSeconds(60), c -> LOG.info("demo.tick")));
    }
}
