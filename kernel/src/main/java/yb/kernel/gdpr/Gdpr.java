package yb.kernel.gdpr;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import yb.kernel.db.Db;
import yb.kernel.db.DbException;
import yb.kernel.jobs.Jobs;
import yb.kernel.module.ModuleException;
import yb.kernel.ws.WebSockets;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.sql.Array;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * Datenexport und Löschung eines Users über die {@link GdprHook}s der Module. Als Port für das Modul auth gedacht
 * ({@code ctx.port(Gdpr.class)}); der Kernel selbst baut keine Route.
 * <p>
 * Export: jeder Hook in Startreihenfolge in einer eigenen tx seines Moduls, Ergebnis ein ZIP.
 * Löschen: {@link #requestDelete} legt die Anfrage an und plant den Job {@value #JOB} in derselben tx.
 * Der Job ruft die Hooks in umgekehrter Startreihenfolge, jeden in einer eigenen tx seines Moduls, und
 * trägt nach jedem Modul {@code modules_done} ein. Ein Retry überspringt die fertigen Module.
 * {@code kernel.gdpr_requests} ist der Nachweis, ohne personenbezogene Inhalte.
 */
public final class Gdpr {

    public static final String JOB = "kernel.gdpr_delete";

    private static final Logger LOG = LoggerFactory.getLogger(Gdpr.class);
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final String KERNEL = "kernel";

    private final Jobs jobs;
    private final Db db;
    private final WebSockets ws;
    /** Aktive Module in Startreihenfolge. */
    private final List<String> order;
    private final Map<String, GdprHook> hooks = new LinkedHashMap<>();
    private boolean started;

    /** Registriert den Job {@value #JOB}. Wird nur vom Kernel erzeugt, vor dem Start der Module. */
    public Gdpr(Jobs jobs, Db db, WebSockets ws, List<String> modulesInStartOrder) {
        this.jobs = jobs;
        this.db = db;
        this.ws = ws;
        this.order = List.copyOf(modulesInStartOrder);
        jobs.registerKernelTask(KERNEL, JOB, GdprDelete.class, this::runDelete);
    }

    /** Nur in {@code start(ctx)}, höchstens einmal pro Modul. */
    public synchronized void register(String module, GdprHook hook) {
        if (started) {
            throw new ModuleException("Modul '" + module + "': gdpr(...) nach dem Start ist nicht erlaubt");
        }
        if (hooks.containsKey(module)) {
            throw new ModuleException("Modul '" + module + "': gdpr(...) ist doppelt");
        }
        hooks.put(module, Objects.requireNonNull(hook, "hook"));
    }

    /** Ab hier keine Registrierung mehr. */
    public synchronized void start() {
        started = true;
    }

    /** Module mit Hook in Startreihenfolge. */
    private synchronized List<String> hooked() {
        List<String> list = new ArrayList<>();
        for (String m : order) {
            if (hooks.containsKey(m)) {
                list.add(m);
            }
        }
        return list;
    }

    private synchronized GdprHook hook(String module) {
        return hooks.get(module);
    }

    /**
     * ZIP mit {@code <modul>.json} pro Modul mit Hook und {@code manifest.json} ({@code createdAt}, {@code modules}).
     * Wirft ein Hook, gibt es eine Exception und keine Bytes. Danach steht eine Zeile {@code export} in der Tabelle.
     */
    public byte[] export(UUID user) {
        Objects.requireNonNull(user, "user");
        List<String> modules = hooked();
        Map<String, JsonNode> parts = new LinkedHashMap<>();
        for (String m : modules) {
            GdprHook h = hook(m);
            JsonNode json = db.tx(m, user, c -> h.export(user, c));
            parts.put(m, json == null ? MAPPER.nullNode() : json);
        }
        ObjectNode manifest = MAPPER.createObjectNode();
        manifest.put("createdAt", Instant.now().toString());
        ArrayNode names = manifest.putArray("modules");
        modules.forEach(names::add);
        byte[] zip;
        try {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            try (ZipOutputStream z = new ZipOutputStream(out)) {
                for (Map.Entry<String, JsonNode> e : parts.entrySet()) {
                    entry(z, e.getKey() + ".json", e.getValue());
                }
                entry(z, "manifest.json", manifest);
            }
            zip = out.toByteArray();
        } catch (IOException e) {
            throw new DbException("Export: ZIP konnte nicht gebaut werden: " + e.getMessage(), e);
        }
        db.kernelTx(c -> {
            try (PreparedStatement p = c.prepareStatement(
                    "INSERT INTO kernel.gdpr_requests (id, user_id, kind, status, done_at) "
                            + "VALUES (?, ?, 'export', 'done', now())")) {
                p.setObject(1, UUID.randomUUID());
                p.setObject(2, user);
                p.executeUpdate();
            }
            return null;
        });
        return zip;
    }

    private static void entry(ZipOutputStream z, String name, JsonNode json) throws IOException {
        z.putNextEntry(new ZipEntry(name));
        z.write(MAPPER.writerWithDefaultPrettyPrinter().writeValueAsBytes(json));
        z.closeEntry();
    }

    /**
     * Legt eine Löschanfrage an und plant {@value #JOB} ein, beides in einer Kernel-tx. Gibt die Id der Anfrage
     * zurück, sie ist auch die Instanz-Id des Jobs. Nicht innerhalb einer anderen tx aufrufen.
     */
    public UUID requestDelete(UUID user, DeleteOptions opts) {
        Objects.requireNonNull(user, "user");
        Objects.requireNonNull(opts, "opts");
        UUID id = UUID.randomUUID();
        String options;
        try {
            options = MAPPER.writeValueAsString(opts);
        } catch (JsonProcessingException e) {
            throw new DbException("Optionen nicht schreibbar", e);
        }
        db.kernelTx(c -> {
            try (PreparedStatement p = c.prepareStatement(
                    "INSERT INTO kernel.gdpr_requests (id, user_id, kind, status, options) "
                            + "VALUES (?, ?, 'delete', 'pending', ?::jsonb)")) {
                p.setObject(1, id);
                p.setObject(2, user);
                p.setString(3, options);
                p.executeUpdate();
            }
            jobs.forModule(KERNEL).schedule(JOB, id.toString(), new GdprDelete(id), Instant.now());
            return null;
        });
        return id;
    }

    private record Request(UUID user, DeleteOptions opts, String status, Set<String> done) {
    }

    /** Der Job: Hooks in umgekehrter Startreihenfolge, danach {@code done} und WS-Verbindungen schließen. */
    private void runDelete(GdprDelete data) {
        Request r = db.kernelTx(c -> load(c, data.requestId()));
        if (r.status().equals("done")) {
            return;
        }
        List<String> modules = new ArrayList<>(hooked());
        Collections.reverse(modules);
        for (String m : modules) {
            if (r.done().contains(m)) {
                continue;
            }
            GdprHook h = hook(m);
            // Währenddessen hält der Job keine Kernel-Verbindung.
            db.tx(m, r.user(), c -> {
                h.delete(r.user(), r.opts(), c);
                return null;
            });
            db.kernelTx(c -> {
                try (PreparedStatement p = c.prepareStatement(
                        "UPDATE kernel.gdpr_requests SET modules_done = array_append(modules_done, ?) "
                                + "WHERE id = ? AND NOT (? = ANY(modules_done))")) {
                    p.setString(1, m);
                    p.setObject(2, data.requestId());
                    p.setString(3, m);
                    p.executeUpdate();
                }
                return null;
            });
        }
        db.kernelTx(c -> {
            try (PreparedStatement p = c.prepareStatement(
                    "UPDATE kernel.gdpr_requests SET status = 'done', done_at = now() WHERE id = ?")) {
                p.setObject(1, data.requestId());
                p.executeUpdate();
            }
            return null;
        });
        try {
            ws.forModule(KERNEL).disconnect(r.user());
        } catch (RuntimeException e) {
            LOG.warn("gdpr: WebSocket-Verbindungen zu Anfrage {} nicht geschlossen", data.requestId(), e);
        }
        LOG.info("gdpr: Löschanfrage {} erledigt, Module {}", data.requestId(), modules);
    }

    private static Request load(Connection c, UUID id) throws SQLException {
        try (PreparedStatement p = c.prepareStatement(
                "SELECT user_id, options::text, status, modules_done FROM kernel.gdpr_requests "
                        + "WHERE id = ? AND kind = 'delete'")) {
            p.setObject(1, id);
            try (ResultSet rs = p.executeQuery()) {
                if (!rs.next()) {
                    throw new DbException("gdpr: Löschanfrage " + id + " gibt es nicht");
                }
                DeleteOptions opts;
                try {
                    opts = MAPPER.readValue(rs.getString(2), DeleteOptions.class);
                } catch (IOException e) {
                    throw new DbException("gdpr: Optionen von " + id + " nicht lesbar", e);
                }
                Array arr = rs.getArray(4);
                Set<String> done = new HashSet<>(Arrays.asList((String[]) arr.getArray()));
                return new Request(rs.getObject(1, UUID.class), opts, rs.getString(3), done);
            }
        }
    }
}
