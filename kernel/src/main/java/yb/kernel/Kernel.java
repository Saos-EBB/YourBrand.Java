package yb.kernel;

import io.javalin.Javalin;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import yb.kernel.config.DbSecrets;
import yb.kernel.config.TenantConfig;
import yb.kernel.db.Db;
import yb.kernel.db.Migrator;
import yb.kernel.db.ModuleDb;
import yb.kernel.http.HttpServer;
import yb.kernel.http.ModuleRoutes;
import yb.kernel.module.Module;
import yb.kernel.module.ModuleContext;
import yb.kernel.module.ModuleException;
import yb.kernel.module.ModuleLoader;
import yb.kernel.module.Ports;

import java.util.List;
import java.util.ServiceLoader;

/** Startet einen Mandanten: Module auflösen, migrieren, Pools öffnen, Module starten, HTTP starten. */
public final class Kernel {

    private static final Logger LOG = LoggerFactory.getLogger(Kernel.class);

    private final Javalin app;
    private final Db db;

    private Kernel(Javalin app, Db db) {
        this.app = app;
        this.db = db;
    }

    public static Kernel start(TenantConfig cfg, DbSecrets secrets) {
        return start(cfg, secrets, ServiceLoader.load(Module.class));
    }

    /** Wie {@link #start(TenantConfig, DbSecrets)}, aber mit vorgegebenen Modulen (für Tests). */
    public static Kernel start(TenantConfig cfg, DbSecrets secrets, Iterable<Module> found) {
        List<Module> modules = ModuleLoader.resolve(cfg.modules(), found);
        List<String> names = modules.stream().map(Module::name).toList();

        Migrator.run(cfg.db().url(), secrets, names);
        Db db = Db.open(cfg.slug(), cfg.db(), secrets, names);
        try {
            ModuleRoutes routes = startModules(modules, cfg, db);
            String version = version();
            Javalin app = startHttp(cfg, db, version, names, routes);
            LOG.info("Tenant {} läuft auf Port {}, Version {}, Module {}", cfg.slug(), app.port(), version, names);
            return new Kernel(app, db);
        } catch (RuntimeException e) {
            db.close();
            throw e;
        }
    }

    private static Javalin startHttp(TenantConfig cfg, Db db, String version, List<String> modules,
                                     ModuleRoutes moduleRoutes) {
        return HttpServer.start(cfg.http(), routes -> {
            routes.get(ModuleRoutes.HEALTH, ctx -> {
                boolean dbOk = db.ping();
                String state = dbOk ? "ok" : "down";
                ctx.status(dbOk ? 200 : 503).json(new Health(state, cfg.slug(), version, modules, state));
            });
            moduleRoutes.install(routes, cfg.http().limits());
        });
    }

    /** Startet die Module in Reihenfolge und sammelt dabei ihre Routen. Wirft eins, bricht der Start ab. */
    private static ModuleRoutes startModules(List<Module> modules, TenantConfig cfg, Db db) {
        Ports ports = new Ports();
        ModuleRoutes routes = new ModuleRoutes();
        for (Module m : modules) {
            try {
                m.start(new ModuleContext(m.name(), cfg.config().get(m.name()), ports, new ModuleDb(db, m.name()), routes));
            } catch (RuntimeException e) {
                LOG.error("Modul '{}' konnte nicht starten", m.name(), e);
                throw new ModuleException("Modul '" + m.name() + "' konnte nicht starten: " + e.getMessage(), e);
            }
        }
        return routes;
    }

    /** Erst HTTP, dann alle Pools. */
    public void stop() {
        app.stop();
        db.close();
    }

    /** Tatsächlich gebundener Port, z. B. wenn mit Port 0 gestartet wurde. */
    public int port() {
        return app.port();
    }

    /** Implementation-Version aus dem Manifest, außerhalb des JARs "dev". */
    private static String version() {
        String v = Kernel.class.getPackage().getImplementationVersion();
        return v == null ? "dev" : v;
    }

    private record Health(String status, String tenant, String version, List<String> modules, String db) {
    }
}
