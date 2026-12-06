package yb.kernel;

import io.javalin.Javalin;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import yb.kernel.config.DbSecrets;
import yb.kernel.crypto.Crypto;
import yb.kernel.storage.LocalDiskStorage;
import yb.kernel.config.TenantConfig;
import yb.kernel.db.Db;
import yb.kernel.db.Migrator;
import yb.kernel.db.ModuleDb;
import yb.kernel.events.Events;
import yb.kernel.gdpr.GdprRegistry;
import yb.kernel.gdpr.GdprService;
import yb.kernel.http.Access;
import yb.kernel.http.HttpServer;
import yb.kernel.http.RouteClass;
import yb.kernel.http.ModuleRoutes;
import yb.kernel.jobs.JobSettings;
import yb.kernel.jobs.Jobs;
import yb.kernel.mail.Mail;
import yb.kernel.mail.Mails;
import yb.kernel.module.Module;
import yb.kernel.module.ModuleContext;
import yb.kernel.module.ModuleException;
import yb.kernel.module.ModuleLoader;
import yb.kernel.module.Ports;
import yb.kernel.module.TenantInfo;
import yb.kernel.settings.Settings;
import yb.kernel.texts.Texts;
import yb.kernel.web.WebRuntime;
import yb.kernel.ws.WebSockets;

import java.nio.file.Path;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.ServiceLoader;

/** Startet einen Mandanten: Module auflösen, migrieren, Pools öffnen, Module starten, Scheduler starten, HTTP starten. */
public final class Kernel {

    private static final Logger LOG = LoggerFactory.getLogger(Kernel.class);

    private final Javalin app;
    private final Jobs jobs;
    private final Db db;
    private final WebSockets ws;
    private final GdprService gdpr;

    /** So lange wartet stop(), bis die Clients den Close-Frame beantwortet haben. */
    private static final Duration WS_CLOSE_WAIT = Duration.ofSeconds(2);

    private Kernel(Javalin app, Jobs jobs, Db db, WebSockets ws, GdprService gdpr) {
        this.gdpr = gdpr;
        this.app = app;
        this.jobs = jobs;
        this.db = db;
        this.ws = ws;
    }

    /** {@code tenantDir}: Ordner der tenant.json. Text-Overrides des Mandanten liegen in {@code <tenantDir>/texts/}. */
    public static Kernel start(TenantConfig cfg, DbSecrets secrets, Crypto crypto, Path tenantDir) {
        return start(cfg, secrets, crypto, tenantDir, ServiceLoader.load(Module.class), JobSettings.DEFAULT);
    }

    /** Mit vorgegebenen Modulen und Mandanten-Ordner (Tests über {@code yb.kernel.TestKernel}). */
    static Kernel start(TenantConfig cfg, DbSecrets secrets, Crypto crypto, Path tenantDir,
                               Iterable<Module> found) {
        return start(cfg, secrets, crypto, tenantDir, found, JobSettings.DEFAULT);
    }

    /** Mit vorgegebenen Modulen und ohne Text-Overrides (für Tests). */
    public static Kernel start(TenantConfig cfg, DbSecrets secrets, Crypto crypto, Iterable<Module> found) {
        return start(cfg, secrets, crypto, null, found, JobSettings.DEFAULT);
    }

    /** Wie oben, mit eigenen Scheduler-Intervallen (Tests). */
    static Kernel start(TenantConfig cfg, DbSecrets secrets, Crypto crypto, Iterable<Module> found,
                        JobSettings jobSettings) {
        return start(cfg, secrets, crypto, null, found, jobSettings);
    }

    static Kernel start(TenantConfig cfg, DbSecrets secrets, Crypto crypto, Path tenantDir, Iterable<Module> found,
                        JobSettings jobSettings) {
        Objects.requireNonNull(crypto, "crypto");
        // Ganz vorn: ein Mandant außerhalb von dev mit Log-Mail scheitert, bevor etwas migriert wird.
        Mail mail = Mails.fromConfig(cfg.slug(), cfg.mail());
        List<Module> modules = ModuleLoader.resolve(cfg.modules(), found);
        List<String> names = modules.stream().map(Module::name).toList();
        // Vor der DB: ein Fehler in den Texten bricht den Start ab, ohne dass migriert wurde.
        Map<String, ClassLoader> loaders = new LinkedHashMap<>();
        modules.forEach(m -> loaders.put(m.name(), m.getClass().getClassLoader()));
        Texts texts = Texts.load(loaders, cfg.texts(), tenantDir == null ? null : tenantDir.resolve("texts"));

        Migrator.runModules(cfg.db().url(), secrets, modules);
        Db db = Db.open(cfg.slug(), cfg.db(), secrets, names, cfg.jobs().threads());
        Jobs jobs = new Jobs();
        WebSockets ws = new WebSockets(cfg.ws(), cfg.http().allowedOrigins(), texts);
        GdprService gdpr;
        try {
            Events events = new Events(jobs, db, names);
            Settings settings = new Settings(db);
            GdprRegistry gdprHooks = new GdprRegistry(names);
            gdpr = gdprHooks.service(jobs, db, ws);
            ModuleRoutes routes = startModules(modules, cfg, db, jobs, events, ws, texts, settings, crypto, gdprHooks, gdpr, mail, tenantDir);
            gdprHooks.close();
            settings.start();
            events.start();
            jobs.start(db, cfg.jobs().threads(), jobSettings);
            String version = version();
            Javalin app = startHttp(cfg, db, version, names, routes, ws, texts, loaders);
            LOG.info("Tenant {} läuft auf Port {}, Version {}, Module {}", cfg.slug(), app.port(), version, names);
            return new Kernel(app, jobs, db, ws, gdpr);
        } catch (RuntimeException e) {
            ws.closeAll(Duration.ZERO); // stoppt den Ping-Thread, falls HTTP danach scheiterte
            jobs.stop();
            db.close();
            throw e;
        }
    }

    private static Javalin startHttp(TenantConfig cfg, Db db, String version, List<String> modules,
                                     ModuleRoutes moduleRoutes, WebSockets ws, Texts texts,
                                     Map<String, ClassLoader> loaders) {
        Map<String, ClassLoader> assetLoaders = new LinkedHashMap<>();
        assetLoaders.put(Texts.KERNEL, Kernel.class.getClassLoader());
        assetLoaders.putAll(loaders);
        WebRuntime web = new WebRuntime(cfg, texts, assetLoaders, moduleRoutes.navEntries());
        moduleRoutes.kernelRoute("/", RouteClass.LIGHT, Access.PUBLIC, web::startPage);
        return HttpServer.start(cfg.http(), texts, ws::configure, moduleRoutes.maxUploadBytes(), web.errorPages(),
                routes -> {
            routes.get(ModuleRoutes.HEALTH, ctx -> {
                boolean dbOk = db.ping();
                String state = dbOk ? "ok" : "down";
                ctx.status(dbOk ? 200 : 503).json(new Health(state, cfg.slug(), version, modules, state));
            });
            web.install(routes);
            moduleRoutes.install(routes, cfg.http().limits(), cfg.http().maxRequestBytes());
            ws.install(routes, moduleRoutes::principal);
        });
    }

    /** Startet die Module in Reihenfolge und sammelt dabei ihre Routen. Wirft eins, bricht der Start ab. */
    private static ModuleRoutes startModules(List<Module> modules, TenantConfig cfg, Db db, Jobs jobs,
                                             Events events, WebSockets ws, Texts texts, Settings settings, Crypto crypto,
                                             GdprRegistry gdprHooks, GdprService gdpr, Mail mail, Path tenantDir) {
        Path storageRoot = cfg.storage() == null ? null : Path.of(cfg.storage().path()).resolve(cfg.slug());
        Ports ports = new Ports();
        ports.provide("kernel", GdprService.class, gdpr);
        ModuleRoutes routes = new ModuleRoutes();
        java.util.Set<String> activeNames = new java.util.HashSet<>();
        for (Module m : modules) {
            activeNames.add(m.name());
        }
        for (Module m : modules) {
            try {
                TenantInfo tenant = new TenantInfo(cfg.slug(), cfg.texts().defaultLanguage(), cfg.texts().languages(),
                        tenantDir == null ? null : tenantDir.resolve(m.name()),
                        cfg.http().allowedOrigins().isEmpty() ? null : cfg.http().allowedOrigins().get(0),
                        cfg.http().trustedProxies(), activeNames);
                m.start(new ModuleContext(m.name(), cfg.config().get(m.name()), ports, new ModuleDb(db, m.name()), routes, jobs, events, ws, texts, settings, crypto,
                        gdprHooks, mail, storageRoot == null ? null : new LocalDiskStorage(storageRoot, m.name()), tenant));
            } catch (RuntimeException e) {
                LOG.error("Modul '{}' konnte nicht starten", m.name(), e);
                throw new ModuleException("Modul '" + m.name() + "' konnte nicht starten: " + e.getMessage(), e);
            }
        }
        return routes;
    }

    /**
     * Erst die WebSocket-Verbindungen (1012, die Clients verbinden sich neu), dann HTTP, dann der Scheduler
     * (laufende Jobs dürfen kurz zu Ende laufen), dann alle Pools.
     */
    public void stop() {
        try {
            ws.closeAll(WS_CLOSE_WAIT);
        } finally {
            stopHttpJobsDb();
        }
    }

    private void stopHttpJobsDb() {
        try {
            app.stop();
        } finally {
            try {
                jobs.stop();
            } finally {
                db.close();
            }
        }
    }

    /** Export und Löschung (Tests; Module nehmen {@code ctx.port(GdprService.class)}). */
    GdprService gdpr() {
        return gdpr;
    }

    /** Der WebSocket-Hub (Tests). */
    WebSockets webSockets() {
        return ws;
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
