package yb.kernel;

import io.javalin.Javalin;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import yb.kernel.config.TenantConfig;

/** Startet den HTTP-Server für genau einen Mandanten. */
public final class Kernel {

    private static final Logger LOG = LoggerFactory.getLogger(Kernel.class);

    private final Javalin app;

    private Kernel(Javalin app) {
        this.app = app;
    }

    public static Kernel start(TenantConfig cfg) {
        String version = version();
        Health health = new Health("ok", cfg.slug(), version);

        Javalin app = Javalin.create(config -> {
            config.concurrency.useVirtualThreads = true;
            config.startup.showJavalinBanner = false;
            config.jetty.port = cfg.http().port();
            config.routes.get("/health", ctx -> ctx.json(health));
        }).start();

        LOG.info("Tenant {} läuft auf Port {}, Version {}", cfg.slug(), app.port(), version);
        return new Kernel(app);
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

    private record Health(String status, String tenant, String version) {
    }
}
