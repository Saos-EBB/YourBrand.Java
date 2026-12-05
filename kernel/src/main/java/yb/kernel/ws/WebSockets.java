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

import java.time.Duration;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;

/**
 * Der WebSocket-Endpunkt {@value #PATH} des Kernels. Vor dem Upgrade: Origin (403) → Principal (401) → Limits (503).
 * Danach Nachrichten {@code {"type":"<modul>.<name>","data":…}} an den Handler des Moduls. Fehler gehen als Frame
 * {@code {"type":"error","code":…}} zurück, die Verbindung bleibt offen.
 */
public final class WebSockets {

    public static final String PATH = ModuleRoutes.WS;

    static final Pattern TYPE = Pattern.compile("^[a-z][a-z0-9_]*\\.[a-z][a-z0-9_.]{1,60}$");

    private static final Logger LOG = LoggerFactory.getLogger(WebSockets.class);
    private static final String PRINCIPAL = "yb.ws.principal";
    private static final ObjectMapper MAPPER = new ObjectMapper()
            .registerModule(new JavaTimeModule())
            .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);

    private record Registered(String module, WsHandler handler) {
    }

    /** Eine offene Verbindung. Der Zähler ist fest pro Sekunde. */
    private static final class Conn {
        final Principal principal;
        final WsContext ctx;
        private long second;
        private int count;

        Conn(Principal principal, WsContext ctx) {
            this.principal = principal;
            this.ctx = ctx;
        }

        synchronized boolean allow(int max) {
            long now = System.nanoTime() / 1_000_000_000L;
            if (now != second) {
                second = now;
                count = 0;
            }
            return ++count <= max;
        }
    }

    private final TenantConfig.Ws cfg;
    private final Set<String> allowedOrigins;
    private final Map<String, Registered> handlers = new HashMap<>();
    private boolean installed;
    /** Nach {@link #install} unveränderlich, damit Nachrichten ohne Lock nachschlagen. */
    private volatile Map<String, Registered> live = Map.of();

    /** Alle offenen Verbindungen, nach Session und nach User. Geändert nur unter {@code this}. */
    private final Map<Session, Conn> conns = new ConcurrentHashMap<>();
    private final Map<UUID, Set<Conn>> byUser = new HashMap<>();

    public WebSockets(TenantConfig.Ws cfg, List<String> allowedOrigins) {
        this.cfg = cfg;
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

    static void checkType(String module, String type) {
        if (type == null || !TYPE.matcher(type).matches()) {
            throw new ModuleException("Modul '" + module + "': WS-Typ '" + type + "' muss auf " + TYPE.pattern() + " passen");
        }
        if (!type.startsWith(module + ".")) {
            throw new ModuleException("Modul '" + module + "': WS-Typ " + type + " hat ein fremdes Präfix, erlaubt ist "
                    + module + ".");
        }
    }

    /** Idle-Timeout und Nachrichtengröße. Eine zu große Nachricht schließt Jetty selbst mit 1009 (Message too big). */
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
        }
        routes.wsBeforeUpgrade(PATH, ctx -> beforeUpgrade(ctx, principals));
        routes.ws(PATH, this::endpoint);
    }

    private void beforeUpgrade(Context ctx, PrincipalResolver principals) {
        String origin = ctx.header("Origin");
        if (origin == null || !allowedOrigins.contains(origin)) {
            throw new ApiError(403, "ws.origin_forbidden");
        }
        Principal p = principals.resolve(ctx).orElseThrow(() -> new ApiError(401, "http.unauthorized"));
        if (!hasRoom(p.userId())) {
            ctx.header("Retry-After", "1");
            throw new ApiError(503, "ws.too_many_connections");
        }
        ctx.attribute(PRINCIPAL, p);
    }

    private synchronized boolean hasRoom(UUID user) {
        return conns.size() < cfg.maxConnections() && byUser.getOrDefault(user, Set.of()).size() < cfg.maxConnectionsPerUser();
    }

    private void endpoint(WsConfig ws) {
        ws.onConnect(ctx -> {
            Principal p = ctx.attribute(PRINCIPAL);
            if (!register(new Conn(p, ctx))) {
                // Zwei Upgrades gleichzeitig können beide durch hasRoom kommen. Hier entscheidet der Zähler.
                ctx.closeSession(WsCloseStatus.TRY_AGAIN_LATER, "ws.too_many_connections");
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
        if (conns.size() >= cfg.maxConnections() || mine.size() >= cfg.maxConnectionsPerUser()) {
            return false;
        }
        conns.put(c.ctx.session, c);
        byUser.computeIfAbsent(user, k -> new HashSet<>()).add(c);
        return true;
    }

    private synchronized void unregister(Session session) {
        Conn c = conns.remove(session);
        if (c == null) {
            return;
        }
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

    private static void error(WsContext ctx, String code, String logId) {
        ObjectNode frame = MAPPER.createObjectNode().put("type", "error").put("code", code);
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
