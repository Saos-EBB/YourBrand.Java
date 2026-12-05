package yb.kernel.ws;

import com.fasterxml.jackson.core.JacksonException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.databind.node.NullNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import io.javalin.config.JettyConfig;
import io.javalin.config.RoutesConfig;
import io.javalin.http.Context;
import io.javalin.websocket.WsCloseStatus;
import io.javalin.websocket.WsConfig;
import io.javalin.websocket.WsContext;
import io.javalin.websocket.WsMessageContext;
import org.eclipse.jetty.websocket.api.Session;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import yb.kernel.config.TenantConfig;
import yb.kernel.http.ApiError;
import yb.kernel.http.ModuleRoutes;
import yb.kernel.http.Principal;
import yb.kernel.http.PrincipalResolver;
import yb.kernel.module.ModuleException;
import yb.kernel.texts.Texts;

import java.time.Duration;
import java.util.HashMap;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import java.util.regex.Pattern;

/**
 * Der WebSocket-Endpunkt {@value #PATH} des Kernels. Vor dem Upgrade: Origin (403) → Principal (401) → Limits (503).
 * Danach Nachrichten {@code {"type":"<modul>.<name>","data":…}} an den Handler des Moduls. Fehler gehen als Frame
 * {@code {"type":"error","code":…,"title":…}} zurück, die Verbindung bleibt offen.
 * <p>
 * Räume: Beim Verbinden fragt der Kernel jedes Modul nach seinen Räumen ({@code <modul>:<id>}) und fügt
 * {@code user:<uuid>} hinzu. Gespeichert wird nichts, nach einem Neustart entstehen die Räume beim Verbinden neu.
 */
public final class WebSockets {

    public static final String PATH = ModuleRoutes.WS;

    static final Pattern ROOM = Pattern.compile("^[a-z][a-z0-9_]*:[A-Za-z0-9_.-]{1,100}$");
    static final String USER_ROOM = "user:";

    static final Pattern TYPE = Pattern.compile("^[a-z][a-z0-9_]*\\.[a-z][a-z0-9_.]{1,60}$");

    private static final Logger LOG = LoggerFactory.getLogger(WebSockets.class);
    private static final String PRINCIPAL = "yb.ws.principal";
    private static final ObjectMapper MAPPER = new ObjectMapper()
            .registerModule(new JavaTimeModule())
            .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);

    private record Registered(String module, WsHandler handler) {
    }

    private record RoomSource(String module, Function<UUID, Set<String>> rooms) {
    }

    /** Eine offene Verbindung. Der Zähler ist fest pro Sekunde. */
    private static final class Conn {
        final Principal principal;
        final WsContext ctx;
        /** Geändert nur unter dem Lock von {@link WebSockets}. */
        final Set<String> rooms = new HashSet<>();
        /**
         * Räume, die ein {@code leave} verlassen hat, während {@code rooms()} der Module noch lief. Sonst würde der
         * spätere Eintrag der Anfangsräume das {@code leave} rückgängig machen. {@code null} nach dem Eintrag.
         */
        Set<String> leftDuringInit = new HashSet<>();
        private long second;
        private int count;
        /** Letzter eingehender Frame (Nachricht, Ping, Pong), {@code System.nanoTime()}. */
        volatile long lastSeen = System.nanoTime();
        /** Vom Sweeper als tot geschlossen: keine Pings mehr, damit Jettys Idle-Timeout greift. */
        volatile boolean dead;

        Conn(Principal principal, WsContext ctx) {
            this.principal = principal;
            this.ctx = ctx;
        }

        synchronized boolean allow(int max) {
            lastSeen = System.nanoTime();
            long now = lastSeen / 1_000_000_000L;
            if (now != second) {
                second = now;
                count = 0;
            }
            return ++count <= max;
        }
    }

    private final TenantConfig.Ws cfg;
    private final Texts texts;
    private final Set<String> allowedOrigins;
    private final Map<String, Registered> handlers = new HashMap<>();
    private boolean installed;
    /** Nach {@link #install} unveränderlich, damit Nachrichten ohne Lock nachschlagen. */
    private volatile Map<String, Registered> live = Map.of();
    private final List<RoomSource> roomSources = new ArrayList<>();
    private volatile List<RoomSource> liveRoomSources = List.of();

    /** Alle offenen Verbindungen, nach Session, User und Raum. Geändert nur unter {@code this}. Kein Raum ist leer. */
    private final Map<Session, Conn> conns = new ConcurrentHashMap<>();
    private final Map<UUID, Set<Conn>> byUser = new HashMap<>();
    private final Map<String, Set<Conn>> rooms = new HashMap<>();
    private final ScheduledExecutorService sweeper = Executors.newSingleThreadScheduledExecutor(
            r -> Thread.ofPlatform().daemon().name("yb-ws-ping").unstarted(r));
    /** Ab {@link #closeAll} gesetzt: keine neuen Verbindungen mehr. */
    private boolean closing;

    public WebSockets(TenantConfig.Ws cfg, List<String> allowedOrigins, Texts texts) {
        this.cfg = cfg;
        this.texts = texts;
        this.allowedOrigins = Set.copyOf(allowedOrigins);
    }

    /** Registriert den Handler für {@code type}. Nur in {@code start(ctx)}, Präfix = eigenes Modul, je Typ einer. */
    public synchronized void handler(String module, String type, WsHandler handler) {
        if (installed) {
            throw new ModuleException("Modul '" + module + "': ws() nach dem Start ist nicht erlaubt, nur in start(ctx)");
        }
        checkType(module, type);
        Registered old = handlers.putIfAbsent(type, new Registered(module, handler));
        if (old != null) {
            throw new ModuleException("WS-Typ " + type + " ist doppelt");
        }
    }

    /** Registriert die Räume eines Moduls, je Modul einmal. Nur in {@code start(ctx)}. */
    public synchronized void rooms(String module, Function<UUID, Set<String>> source) {
        if (installed) {
            throw new ModuleException("Modul '" + module + "': rooms() nach dem Start ist nicht erlaubt, nur in start(ctx)");
        }
        if (roomSources.stream().anyMatch(s -> s.module().equals(module))) {
            throw new ModuleException("Modul '" + module + "': rooms() ist doppelt");
        }
        roomSources.add(new RoomSource(module, Objects.requireNonNull(source, "rooms")));
    }

    /** Der Hub im Namen eines Moduls: publish, join, leave, disconnect. */
    public WsHub forModule(String module) {
        // user:<uuid> gehört dem Kernel. Ein Modul "user" verhindert schon der ModuleLoader, hier zur Sicherheit.
        if (USER_ROOM.equals(module + ":")) {
            throw new ModuleException("Modulname 'user' ist reserviert");
        }
        return new WsHub(this, module);
    }

    static void checkType(String module, String type) {
        if (type == null || !TYPE.matcher(type).matches()) {
            throw new ModuleException("Modul '" + module + "': WS-Typ '" + type + "' muss auf " + TYPE.pattern() + " passen");
        }
        if (!type.startsWith(module + ".")) {
            throw new ModuleException("Modul '" + module + "': WS-Typ " + type + " hat ein fremdes Präfix, erlaubt ist "
                    + module + ".");
        }
    }

    /**
     * Idle-Timeout und Nachrichtengröße. Eine zu große Nachricht schließt Jetty selbst mit 1009 (Message too big).
     * Lebende Verbindungen hält der Server mit eigenen Pings offen, tote schließt er selbst (siehe {@link #sweep}).
     */
    public void configure(JettyConfig jetty) {
        jetty.modifyWebSocketServletFactory(f -> {
            f.setIdleTimeout(Duration.ofSeconds(cfg.idleTimeoutSeconds()));
            f.setMaxTextMessageSize(cfg.maxMessageBytes());
            f.setMaxBinaryMessageSize(cfg.maxMessageBytes());
        });
    }

    /** Hängt {@value #PATH} ein. {@code principals} ist derselbe Resolver wie bei HTTP. */
    public void install(RoutesConfig routes, PrincipalResolver principals) {
        synchronized (this) {
            installed = true;
            live = Map.copyOf(handlers);
            liveRoomSources = List.copyOf(roomSources);
        }
        routes.wsBeforeUpgrade(PATH, ctx -> beforeUpgrade(ctx, principals));
        routes.ws(PATH, this::endpoint);
        long interval = Math.max(1, cfg.idleTimeoutSeconds() / 2);
        sweeper.scheduleAtFixedRate(this::sweep, interval, interval, TimeUnit.SECONDS);
    }

    /**
     * Pingt jede Verbindung im halben Idle-Timeout. Kam länger als der Idle-Timeout nichts zurück (kein Pong, keine
     * Nachricht), ist die Gegenseite weg: Close 1001 und keine Pings mehr. Javalins {@code enableAutomaticPings}
     * reicht dafür nicht. Jeder gesendete Ping setzt Jettys Idle-Timer zurück, eine tote Verbindung würde also nie
     * geschlossen und belegte ihren Platz in den Limits.
     */
    private void sweep() {
        long idle = TimeUnit.SECONDS.toNanos(cfg.idleTimeoutSeconds());
        long now = System.nanoTime();
        for (Conn c : conns.values()) {
            if (c.dead) {
                continue;
            }
            try {
                if (now - c.lastSeen > idle) {
                    c.dead = true;
                    c.ctx.closeSession(WsCloseStatus.GOING_AWAY, "ws.idle");
                } else {
                    c.ctx.sendPing();
                }
            } catch (RuntimeException e) {
                LOG.debug("Ping übersprungen: {}", e.toString());
            }
        }
    }

    private void beforeUpgrade(Context ctx, PrincipalResolver principals) {
        String origin = ctx.header("Origin");
        if (origin == null || !allowedOrigins.contains(origin)) {
            throw new ApiError(403, "ws.origin_forbidden");
        }
        Principal p = principals.resolve(ctx).orElseThrow(() -> new ApiError(401, "http.unauthorized"));
        if (!hasCapacity(p.userId())) {
            ctx.header("Retry-After", "1");
            throw new ApiError(503, closingNow() ? "ws.restarting" : "ws.too_many_connections");
        }
        ctx.attribute(PRINCIPAL, p);
    }

    private synchronized boolean closingNow() {
        return closing;
    }

    private synchronized boolean hasCapacity(UUID user) {
        return !closing && conns.size() < cfg.maxConnections() && byUser.getOrDefault(user, Set.of()).size() < cfg.maxConnectionsPerUser();
    }

    private void endpoint(WsConfig ws) {
        ws.onConnect(ctx -> {
            Principal p = ctx.attribute(PRINCIPAL);
            Conn c = new Conn(p, ctx);
            if (!register(c)) {
                // Zwei Upgrades gleichzeitig können beide durch hasCapacity kommen. Hier entscheidet der Zähler.
                if (closingNow()) {
                    ctx.closeSession(WsCloseStatus.SERVICE_RESTART, "ws.restarting");
                } else {
                    ctx.closeSession(WsCloseStatus.TRY_AGAIN_LATER, "ws.too_many_connections");
                }
                return;
            }
            Set<String> initial = initialRooms(p.userId());
            synchronized (this) {
                if (conns.get(ctx.session) == c) { // inzwischen geschlossen: nichts mehr eintragen
                    initial.removeAll(c.leftDuringInit);
                    initial.forEach(room -> join(c, room));
                }
                c.leftDuringInit = null;
            }
        });
        ws.onMessage(this::message);
        // Javalin antwortet auf jeden Ping selbst mit einem Pong. Pings und Pongs zählen deshalb mit.
        ws.onPing(this::countControl);
        ws.onPong(this::countControl);
        ws.onBinaryMessage(ctx -> ctx.closeSession(WsCloseStatus.UNSUPPORTED_DATA, "ws.text_only"));
        ws.onClose(ctx -> unregister(ctx.session));
        ws.onError(ctx -> unregister(ctx.session));
    }

    private synchronized boolean register(Conn c) {
        UUID user = c.principal.userId();
        Set<Conn> mine = byUser.getOrDefault(user, Set.of());
        if (closing || conns.size() >= cfg.maxConnections() || mine.size() >= cfg.maxConnectionsPerUser()) {
            return false;
        }
        conns.put(c.ctx.session, c);
        byUser.computeIfAbsent(user, k -> new HashSet<>()).add(c);
        // Der eigene User-Raum gilt sofort, auch wenn rooms() eines Moduls dauert.
        join(c, USER_ROOM + user);
        return true;
    }

    /** Die Räume aller Module. Ein Raum mit fremdem Präfix wird verworfen. */
    private Set<String> initialRooms(UUID user) {
        Set<String> result = new LinkedHashSet<>();
        for (RoomSource s : liveRoomSources) {
            Set<String> found;
            try {
                found = s.rooms().apply(user);
            } catch (RuntimeException e) {
                String logId = UUID.randomUUID().toString();
                LOG.error("rooms() von Modul '{}' fehlgeschlagen, Verbindung ohne seine Räume, logId={}", s.module(), logId, e);
                continue;
            }
            for (String room : found == null ? Set.<String>of() : found) {
                if (isOwnRoom(s.module(), room)) {
                    result.add(room);
                } else {
                    LOG.warn("rooms() von Modul '{}': Raum '{}' verworfen, erlaubt ist {}:<id>", s.module(), room, s.module());
                }
            }
        }
        return result;
    }

    private static boolean isOwnRoom(String module, String room) {
        return room != null && ROOM.matcher(room).matches() && room.startsWith(module + ":");
    }

    /** Eigener Raum oder, wenn {@code userRoom}, {@code user:<uuid>}. Sonst {@link ModuleException}. */
    private static void checkRoom(String module, String room, boolean userRoom) {
        if (isOwnRoom(module, room)) {
            return;
        }
        if (userRoom && room != null && room.startsWith(USER_ROOM)) {
            try {
                if (UUID.fromString(room.substring(USER_ROOM.length())).toString().equals(room.substring(USER_ROOM.length()))) {
                    return;
                }
            } catch (IllegalArgumentException e) {
                // fällt unten in den Fehler
            }
        }
        throw new ModuleException("Modul '" + module + "': Raum '" + room + "' gehört nicht dem Modul, erlaubt ist "
                + module + ":<id>" + (userRoom ? " oder user:<uuid>" : ""));
    }

    private void join(Conn c, String room) {
        if (c.rooms.add(room)) {
            rooms.computeIfAbsent(room, k -> new HashSet<>()).add(c);
        }
    }

    private void leave(Conn c, String room) {
        if (c.rooms.remove(room)) {
            Set<Conn> members = rooms.get(room);
            members.remove(c);
            if (members.isEmpty()) {
                rooms.remove(room);
            }
        }
    }

    /** Siehe {@link WsHub#publish}. */
    void publish(String module, String room, String type, Object data) {
        checkType(module, type);
        checkRoom(module, room, true);
        String frame = frame(type, data);
        List<Conn> targets;
        synchronized (this) {
            targets = List.copyOf(rooms.getOrDefault(room, Set.of()));
        }
        for (Conn c : targets) {
            try {
                c.ctx.send(frame);
            } catch (RuntimeException e) {
                // Eine Verbindung, die gerade schließt, darf die übrigen Empfänger nicht aufhalten.
                LOG.debug("publish an {} übersprungen: {}", room, e.toString());
            }
        }
    }

    /** Siehe {@link WsHub#join}. */
    synchronized void join(String module, UUID user, String room) {
        checkRoom(module, room, false);
        byUser.getOrDefault(user, Set.of()).forEach(c -> {
            join(c, room);
            if (c.leftDuringInit != null) {
                c.leftDuringInit.remove(room);
            }
        });
    }

    /** Siehe {@link WsHub#leave}. */
    synchronized void leave(String module, UUID user, String room) {
        checkRoom(module, room, false);
        byUser.getOrDefault(user, Set.of()).forEach(c -> {
            leave(c, room);
            if (c.leftDuringInit != null) {
                c.leftDuringInit.add(room);
            }
        });
    }

    /** Siehe {@link WsHub#disconnect}. */
    void disconnect(UUID user) {
        List<Conn> mine;
        synchronized (this) {
            mine = List.copyOf(byUser.getOrDefault(user, Set.of()));
        }
        mine.forEach(c -> c.ctx.closeSession(WsCloseStatus.NORMAL_CLOSURE, "ws.disconnected"));
    }

    /**
     * Schließt alle Verbindungen mit 1012 (Service Restart), damit die Clients sich neu verbinden, und nimmt keine
     * neuen mehr an. Wartet höchstens {@code maxWait}, bis die Clients den Close beantwortet haben.
     */
    public void closeAll(Duration maxWait) {
        List<Conn> all;
        sweeper.shutdownNow();
        synchronized (this) {
            closing = true;
            all = List.copyOf(conns.values());
        }
        for (Conn c : all) {
            try {
                c.ctx.closeSession(WsCloseStatus.SERVICE_RESTART, "ws.restarting");
            } catch (RuntimeException e) {
                LOG.debug("Close beim Shutdown übersprungen: {}", e.toString());
            }
        }
        long until = System.nanoTime() + maxWait.toNanos();
        while (!conns.isEmpty() && System.nanoTime() < until) {
            try {
                Thread.sleep(10);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
        }
    }

    /** Die Räume mit mindestens einer Verbindung, für Tests und Diagnose. */
    public synchronized Set<String> activeRooms() {
        return Set.copyOf(rooms.keySet());
    }

    /** Anzahl offener Verbindungen, für Tests und Diagnose. */
    public int connectionCount() {
        return conns.size();
    }

    private synchronized void unregister(Session session) {
        Conn c = conns.remove(session);
        if (c == null) {
            return;
        }
        List.copyOf(c.rooms).forEach(room -> leave(c, room));
        Set<Conn> mine = byUser.get(c.principal.userId());
        mine.remove(c);
        if (mine.isEmpty()) {
            byUser.remove(c.principal.userId());
        }
    }

    private void countControl(WsContext ctx) {
        Conn c = conns.get(ctx.session);
        if (c != null && !c.allow(cfg.maxMessagesPerSecond())) {
            ctx.closeSession(WsCloseStatus.POLICY_VIOLATION, "ws.rate_limited");
        }
    }

    private void message(WsMessageContext ctx) {
        Conn c = conns.get(ctx.session);
        if (c == null) {
            return; // abgelehnt oder schon geschlossen
        }
        if (!c.allow(cfg.maxMessagesPerSecond())) {
            ctx.closeSession(WsCloseStatus.POLICY_VIOLATION, "ws.rate_limited");
            return;
        }
        JsonNode msg;
        try {
            msg = MAPPER.readTree(ctx.message());
        } catch (JacksonException e) {
            error(ctx, "ws.bad_message", null);
            return;
        }
        if (msg == null || !msg.isObject() || !msg.path("type").isTextual()) {
            error(ctx, "ws.bad_message", null);
            return;
        }
        Registered r = live.get(msg.get("type").asText());
        if (r == null) {
            error(ctx, "ws.unknown_type", null);
            return;
        }
        JsonNode data = msg.has("data") ? msg.get("data") : NullNode.instance;
        try {
            r.handler().handle(new WsCall(r.module(), c.principal, data, ctx));
        } catch (ApiError e) {
            error(ctx, e.code(), null);
        } catch (Exception e) {
            String logId = UUID.randomUUID().toString();
            LOG.error("WS-Handler {} fehlgeschlagen, logId={}", msg.get("type").asText(), logId, e);
            error(ctx, "ws.internal", logId);
        }
    }

    private void error(WsContext ctx, String code, String logId) {
        ObjectNode frame = MAPPER.createObjectNode().put("type", "error").put("code", code)
                .put("title", texts.get(texts.defaultLanguage(), code));
        if (logId != null) {
            frame.put("logId", logId);
        }
        ctx.send(frame.toString());
    }

    static String frame(String type, Object data) {
        ObjectNode frame = MAPPER.createObjectNode().put("type", type);
        frame.set("data", MAPPER.valueToTree(data));
        return frame.toString();
    }
}
