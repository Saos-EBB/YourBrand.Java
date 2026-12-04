package yb.kernel;

import io.javalin.Javalin;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import yb.kernel.config.TenantConfig;
import yb.kernel.module.Module;
import yb.kernel.module.ModuleContext;
import yb.kernel.module.ModuleException;
import yb.kernel.module.ModuleLoader;
import yb.kernel.module.Ports;

import java.util.List;
import java.util.ServiceLoader;

/** Startet den HTTP-Server für genau einen Mandanten. */
public final class Kernel {

    private static final Logger LOG = LoggerFactory.getLogger(Kernel.class);

    private final Javalin app;

    private Kernel(Javalin app) {
        this.app = app;
    }

    public static Kernel start(TenantConfig cfg) {
        return start(cfg, ServiceLoader.load(Module.class));
    }

    /** Wie {@link #start(TenantConfig)}, aber mit vorgegebenen Modulen (für Tests). */
    public static Kernel start(TenantConfig cfg, Iterable<Module> found) {
        List<Module> modules = ModuleLoader.resolve(cfg.modules(), found);
        startModules(modules, cfg);
        List<String> names = modules.stream().map(Module::name).toList();

        String version = version();
        Health health = new Health("ok", cfg.slug(), version, names);

        Javalin app = Javalin.create(config -> {
            config.concurrency.useVirtualThreads = true;
            config.startup.showJavalinBanner = false;
            config.jetty.port = cfg.http().port();
            config.routes.get("/health", ctx -> ctx.json(health));
        }).start();

        LOG.info("Tenant {} läuft auf Port {}, Version {}, Module {}", cfg.slug(), app.port(), version, names);
        return new Kernel(app);
    }

    /** Startet die Module in Reihenfolge. Wirft eins, bricht der Start ab. */
    private static void startModules(List<Module> modules, TenantConfig cfg) {
        Ports ports = new Ports();
        for (Module m : modules) {
            try {
                m.start(new ModuleContext(m.name(), cfg.config().get(m.name()), ports));
            } catch (RuntimeException e) {
                LOG.error("Modul '{}' konnte nicht starten", m.name(), e);
                throw new ModuleException("Modul '" + m.name() + "' konnte nicht starten: " + e.getMessage(), e);
            }
        }
    }

    public void stop() {
        app.stop();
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

    private record Health(String status, String tenant, String version, List<String> modules) {
    }
}
