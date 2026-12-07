package yb.kernel.module;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import io.javalin.http.Handler;
import io.javalin.http.HandlerType;
import yb.kernel.crypto.Crypto;
import yb.kernel.gdpr.GdprRegistry;
import yb.kernel.gdpr.GdprHook;
import yb.kernel.db.ModuleDb;
import yb.kernel.http.Access;
import yb.kernel.http.ModuleRoutes;
import yb.kernel.http.PrincipalResolver;
import yb.kernel.http.RouteClass;
import yb.kernel.http.UploadHandler;
import yb.kernel.events.Events;
import yb.kernel.events.ModuleEvents;
import yb.kernel.jobs.Jobs;
import yb.kernel.jobs.ModuleJobs;
import yb.kernel.jobs.OneTimeJob;
import yb.kernel.jobs.RecurringJob;
import yb.kernel.mail.Mail;
import yb.kernel.settings.ModuleSettings;
import yb.kernel.storage.Storage;
import yb.kernel.settings.Settings;
import yb.kernel.texts.Texts;
import yb.kernel.ws.WebSockets;
import yb.kernel.ws.WsHandler;
import yb.kernel.ws.WsHub;

import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;

/**
 * Was ein Modul in {@link Module#start(ModuleContext)} vom Kernel bekommt.
 * Bewusst eine Klasse und kein Interface: es gibt genau eine Implementierung.
 */
public final class ModuleContext {

    private final String moduleName;
    private final JsonNode config;
    private final Ports ports;
    private final ModuleDb db;
    private final ModuleRoutes routes;
    private final Jobs jobs;
    private final ModuleJobs moduleJobs;
    private final ModuleEvents moduleEvents;
    private final WebSockets webSockets;
    private final WsHub wsHub;
    private final Texts texts;
    private final Settings settings;
    private final ModuleSettings moduleSettings;
    private final Crypto crypto;
    private final GdprRegistry gdpr;
    private final Mail mail;
    private final Storage storage;
    private final TenantInfo tenant;

    /** Ohne GDPR, Mail und Storage (Tests): {@link #gdpr}, {@link #mail} und {@link #storage} werfen dann eine {@link ModuleException}. */
    public ModuleContext(String moduleName, JsonNode config, Ports ports, ModuleDb db, ModuleRoutes routes, Jobs jobs,
                         Events events, WebSockets webSockets, Texts texts, Settings settings, Crypto crypto) {
        this(moduleName, config, ports, db, routes, jobs, events, webSockets, texts, settings, crypto, null, null, null);
    }

    /** Wird nur vom Kernel erzeugt. {@code config} darf null sein, wenn tenant.json keinen Block hat. */
    public ModuleContext(String moduleName, JsonNode config, Ports ports, ModuleDb db, ModuleRoutes routes, Jobs jobs,
                         Events events, WebSockets webSockets, Texts texts, Settings settings, Crypto crypto,
                         GdprRegistry gdpr, Mail mail, Storage storage) {
        this(moduleName, config, ports, db, routes, jobs, events, webSockets, texts, settings, crypto, gdpr, mail, storage, null);
    }

    /** Wie oben, mit Angaben zum Mandanten ({@link #tenant()}). */
    public ModuleContext(String moduleName, JsonNode config, Ports ports, ModuleDb db, ModuleRoutes routes, Jobs jobs,
                         Events events, WebSockets webSockets, Texts texts, Settings settings, Crypto crypto,
                         GdprRegistry gdpr, Mail mail, Storage storage, TenantInfo tenant) {
        this.tenant = tenant;
        this.gdpr = gdpr;
        this.mail = mail;
        this.storage = storage;
        this.moduleName = moduleName;
        this.config = config == null ? JsonNodeFactory.instance.objectNode() : config;
        this.ports = ports;
        this.db = db;
        this.routes = routes;
        this.jobs = jobs;
        this.moduleJobs = new ModuleJobs(jobs, moduleName);
        this.moduleEvents = new ModuleEvents(events, moduleName);
        this.webSockets = webSockets;
        this.wsHub = webSockets.forModule(moduleName);
        this.texts = texts;
        this.settings = settings;
        this.crypto = crypto;
        this.moduleSettings = settings.forModule(moduleName);
    }

    public String moduleName() {
        return moduleName;
    }

    /** Der eigene Block aus tenant.json, nie {@code null} (fehlt er: leeres Objekt). */
    public JsonNode config() {
        return config;
    }

    /** Slug, Sprachen und Ordner der tenant.json. In Tests ohne Mandant eine {@link ModuleException}. */
    public TenantInfo tenant() {
        if (tenant == null) {
            throw new ModuleException("Modul '" + moduleName + "': tenant() ist in diesem Kontext nicht verfügbar");
        }
        return tenant;
    }

    /** Daten nur über {@code db().tx(...)}: läuft unter der Rolle dieses Moduls. */
    public ModuleDb db() {
        return db;
    }

    /**
     * Registriert eine Route. Der Kernel wickelt den Handler ein: Principal → Access → Handler, Fehler als problem+json.
     * Der Pfad beginnt mit /, Methode plus Pfad ist über alle Module eindeutig, {@code /health} ist reserviert.
     */
    public void route(HandlerType method, String path, RouteClass routeClass, Access access, Handler handler) {
        routes.add(moduleName, method, path, routeClass, access, handler);
    }

    /**
     * Registriert eine POST-Route mit eigenem Body-Limit {@code maxBytes}. Fehlt {@code Content-Length} oder ist sie
     * größer, antwortet der Kernel mit 413 {@code http.too_large}, der {@code body} bricht nach {@code maxBytes} Bytes
     * ebenfalls mit 413 ab. Sonst wie {@link #route}. Nur in {@code start(ctx)}.
     */
    public void upload(String path, RouteClass routeClass, Access access, long maxBytes, UploadHandler handler) {
        routes.addUpload(moduleName, path, routeClass, access, maxBytes, handler);
    }

    /**
     * Meldet einen Eintrag der Navigation an (Kopf jeder Seite). {@code textKey} ist ein Text-Key dieses Moduls,
     * {@code path} ein absoluter Pfad. Der Eintrag erscheint nur für Nutzer, die {@code access} erfüllen
     * ({@code PUBLIC} immer, {@code USER} mit Principal, {@code role(..)} mit der Rolle). Aufsteigend nach {@code order}.
     * Nur in {@code start(ctx)}.
     */
    public void nav(String textKey, String path, Access access, int order) {
        routes.nav(moduleName, textKey, path, access, order);
    }

    /**
     * Wie {@link #nav(String, String, String, Access, int)}, mit einer Zahl hinter dem Text (z. B. ungelesene
     * Nachrichten). Der Kernel ruft {@code badge} nur für angemeldete User und sichtbare Einträge, nie auf
     * Fehlerseiten. Ab 1 erscheint {@code <span class="nav-badge" data-nav-badge>N</span>}, ab 100 {@code 99+}.
     * Wirft {@code badge}, fehlt nur die Zahl (WARN).
     */
    public void nav(String textKey, String path, Access access, int order, yb.kernel.web.NavBadge badge) {
        routes.nav(moduleName, textKey, path, access, order, badge);
    }

    /** Setzt den einen PrincipalResolver. Setzt ihn ein zweites Modul, ist das ein Startfehler. */
    public void principalResolver(PrincipalResolver resolver) {
        routes.principalResolver(moduleName, resolver);
    }

    /** Registriert einen einmaligen Job {@code <modul>.<name>}. Nur in {@code start(ctx)}. */
    public void job(OneTimeJob<?> job) {
        jobs.register(moduleName, job);
    }

    /** Registriert einen wiederkehrenden Job {@code <modul>.<name>}. Nur in {@code start(ctx)}. */
    public void job(RecurringJob job) {
        jobs.register(moduleName, job);
    }

    /** Einplanen eigener Jobs, nur innerhalb von {@code db().tx(...)}. */
    public ModuleJobs jobs() {
        return moduleJobs;
    }

    /** Events: {@code on} beim Start, {@code emit}/{@code later} nur in {@code db().tx(...)}. */
    public ModuleEvents events() {
        return moduleEvents;
    }

    /**
     * Registriert den Handler für eingehende WebSocket-Nachrichten {@code type} ({@code <modul>.<name>}).
     * Nur in {@code start(ctx)}. Fremdes Präfix oder ein zweiter Handler für denselben Typ ist ein Startfehler.
     */
    public void ws(String type, WsHandler handler) {
        webSockets.handler(moduleName, type, handler);
    }

    /**
     * Räume eines Users, aufgerufen bei jeder neuen WebSocket-Verbindung. Leitet sie immer aus der DB ab
     * ({@code db().tx(user, …)}), nie speichern. Namen {@code <modul>:<id>}, ein fremdes Präfix wird verworfen.
     */
    public void rooms(Function<UUID, Set<String>> rooms) {
        webSockets.rooms(moduleName, rooms);
    }

    /** publish, join, leave, disconnect für Verbindungen in dieser JVM. */
    public WsHub wsHub() {
        return wsHub;
    }

    /** Die Texte aller Module ({@code texts().get(lang, key, args…)}), dieselbe Instanz für alle. */
    public Texts texts() {
        return texts;
    }

    /**
     * Deklariert ein Setting mit Typ und Default (nicht null). Nur in {@code start(ctx)}. Erlaubt sind Typen, die
     * Jackson (de)serialisieren kann. Name: {@code ^[a-z][a-z0-9_.]{1,60}$}.
     */
    public <T> void setting(String name, Class<T> type, T defaultValue) {
        settings.declare(moduleName, name, type, defaultValue);
    }

    /** {@code get(name)} und {@code set(name, value, by)} der eigenen Settings. */
    public ModuleSettings settings() {
        return moduleSettings;
    }

    /**
     * Feldverschlüsselung ({@code fields()}, AES-256-GCM, AAD immer mit Ort und ID) und Such-Hash ({@code search()},
     * HMAC-SHA256). Suchfelder immer über den Hash, nie Klartext indizieren.
     */
    public Crypto crypto() {
        return crypto;
    }

    /**
     * Meldet den Hook für Export und Löschung der Daten eines Users. Nur in {@code start(ctx)}, höchstens einmal
     * pro Modul. Der Hook läuft in einer tx des Moduls. Siehe {@link GdprHook}.
     */
    public void gdpr(GdprHook hook) {
        if (gdpr == null) {
            throw new ModuleException("Modul '" + moduleName + "': gdpr(...) ist in diesem Kontext nicht verfügbar");
        }
        gdpr.register(moduleName, hook);
    }

    /** Mail-Versand. Ohne {@code mail}-Block in tenant.json ist das eine {@link ModuleException}. */
    public Mail mail() {
        if (mail == null) {
            throw new ModuleException("Modul '" + moduleName + "' nutzt ctx.mail(), aber es gibt kein mail in tenant.json");
        }
        return mail;
    }

    /** Dateiablage, an dieses Modul gebunden (Keys beginnen mit {@code <modul>/}). Braucht {@code storage} in tenant.json. */
    public Storage storage() {
        if (storage == null) {
            throw new ModuleException("Modul '" + moduleName + "': kein storage in tenant.json konfiguriert");
        }
        return storage;
    }

    public <P> void provide(Class<P> port, P impl) {
        ports.provide(moduleName, port, impl);
    }

    /** Der Port muss angeboten sein, sonst {@link ModuleException}. */
    public <P> P port(Class<P> port) {
        return ports.port(moduleName, port);
    }

    public <P> Optional<P> optionalPort(Class<P> port) {
        return ports.optionalPort(port);
    }
}
