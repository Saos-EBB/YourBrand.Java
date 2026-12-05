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
import java.util.function.Supplier;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * Datenexport und Löschung eines Users über die {@link GdprHook}s der Module (Implementierung von {@link GdprService}).
 * Nur der Kernel kennt die Klasse, Module sehen den Port. Der Kernel selbst baut keine Route.
 * <p>
 * Export: jeder Hook in Startreihenfolge in einer eigenen tx seines Moduls, Ergebnis ein ZIP (im Speicher).
 * Löschen: {@link #requestDelete} legt die Anfrage samt Modulliste an und plant den Job {@value #JOB} in derselben tx.
 * Der Job arbeitet genau diese Liste ab (umgekehrte Startreihenfolge), jedes Modul in einer eigenen tx, und
 * trägt nach jedem Modul {@code modules_done} ein. Ein Retry überspringt die fertigen Module.
 * {@code kernel.gdpr_requests} ist der Nachweis, ohne personenbezogene Inhalte.
 */
final class Gdpr implements GdprService {

    static final String JOB = "kernel.gdpr_delete";

    private static final Logger LOG = LoggerFactory.getLogger(Gdpr.class);
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final String KERNEL = "kernel";

    private final GdprRegistry registry;
    private final Jobs jobs;
    private final Db db;
    private final WebSockets ws;

    /** Registriert den Job {@value #JOB}. */
    Gdpr(GdprRegistry registry, Jobs jobs, Db db, WebSockets ws) {
        this.registry = registry;
        this.jobs = jobs;
        this.db = db;
        this.ws = ws;
        jobs.registerKernelTask(KERNEL, JOB, GdprDelete.class, this::runDelete);
    }

    private static void requireNoTx(String what) {
        if (Db.currentTx().isPresent()) {
            throw new DbException("gdpr: " + what + " geht nicht innerhalb einer tx");
        }
    }

    /**
     * Ruft einen Hook über {@code call}. Scheitert er, steht im Log nur Modul, Anfrage, Exception-Klasse und
     * SQLState, und die neue Exception hat weder Originaltext noch Cause: Beides könnte Daten des Users enthalten.
     */
    private static <T> T guarded(String module, UUID request, String what, Supplier<T> call) {
        try {
            return call.get();
        } catch (RuntimeException e) {
            Throwable root = e;
            String sqlState = null;
            for (Throwable t = e; t != null; t = t.getCause()) {
                root = t;
                if (t instanceof SQLException se && sqlState == null) {
                    sqlState = se.getSQLState();
                }
            }
            LOG.warn("gdpr: {} von Modul {} fehlgeschlagen, Anfrage {}, {}, SQLState {}",
                    what, module, request, root.getClass().getName(), sqlState);
            throw new ModuleException("gdpr: " + what + " von Modul '" + module + "' fehlgeschlagen ("
                    + root.getClass().getSimpleName() + ")");
        }
    }

    @Override
    public byte[] export(UUID user) {
        Objects.requireNonNull(user, "user");
        requireNoTx("export");
        List<String> modules = registry.hooked();
        Map<String, JsonNode> parts = new LinkedHashMap<>();
        for (String m : modules) {
            GdprHook h = registry.hook(m);
            JsonNode json = guarded(m, null, "export", () -> db.tx(m, user, c -> h.export(user, c)));
            parts.put(m, json == null ? MAPPER.nullNode() : json);
        }
        ObjectNode manifest = MAPPER.createObjectNode();
        manifest.put("createdAt", Instant.now().toString());
        ArrayNode names = manifest.putArray("modules");
        modules.forEach(names::add);
        ArrayNode without = manifest.putArray("modulesWithoutHook");
        registry.withoutHook().forEach(without::add);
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
            throw new DbException("Export: ZIP konnte nicht gebaut werden");
        }
        db.kernelTx(c -> {
            try (PreparedStatement p = c.prepareStatement(
                    "INSERT INTO kernel.gdpr_requests (id, user_id, kind, status, modules, done_at) "
                            + "VALUES (?, ?, 'export', 'done', ?, now())")) {
                p.setObject(1, UUID.randomUUID());
                p.setObject(2, user);
                p.setArray(3, c.createArrayOf("text", modules.toArray()));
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

    @Override
    public UUID requestDelete(UUID user, DeleteOptions opts) {
        Objects.requireNonNull(user, "user");
        Objects.requireNonNull(opts, "opts");
        requireNoTx("requestDelete");
        UUID id = UUID.randomUUID();
        String options;
        try {
            options = MAPPER.writeValueAsString(opts);
        } catch (JsonProcessingException e) {
            throw new DbException("Optionen nicht schreibbar");
        }
        // Reihenfolge der Löschung, wie sie jetzt gilt: umgekehrte Startreihenfolge, nur Module mit Hook.
        List<String> modules = new ArrayList<>(registry.hooked());
        Collections.reverse(modules);
        return db.kernelTx(c -> {
            boolean created;
            try (PreparedStatement p = c.prepareStatement(
                    "INSERT INTO kernel.gdpr_requests (id, user_id, kind, status, options, modules) "
                            + "VALUES (?, ?, 'delete', 'pending', ?::jsonb, ?) "
                            + "ON CONFLICT (user_id) WHERE kind = 'delete' AND status = 'pending' DO NOTHING")) {
                p.setObject(1, id);
                p.setObject(2, user);
                p.setString(3, options);
                p.setArray(4, c.createArrayOf("text", modules.toArray()));
                created = p.executeUpdate() == 1;
            }
            if (created) {
                jobs.forModule(KERNEL).schedule(JOB, id.toString(), new GdprDelete(id), Instant.now());
                return id;
            }
            try (PreparedStatement p = c.prepareStatement(
                    "SELECT id FROM kernel.gdpr_requests WHERE user_id = ? AND kind = 'delete' AND status = 'pending'")) {
                p.setObject(1, user);
                try (ResultSet rs = p.executeQuery()) {
                    if (!rs.next()) {
                        throw new DbException("gdpr: offene Löschanfrage nicht gefunden");
                    }
                    return rs.getObject(1, UUID.class);
                }
            }
        });
    }

    private record Request(UUID user, DeleteOptions opts, String status, List<String> modules, Set<String> done) {
    }

    /** Der Job: genau die Module aus der Anfrage, danach {@code done} und WS-Verbindungen schließen. */
    private void runDelete(GdprDelete data) {
        UUID id = data.requestId();
        Request r = db.kernelTx(c -> load(c, id));
        if (r == null) {
            LOG.warn("gdpr: Löschanfrage {} gibt es nicht, Job wird verworfen", id);
            return;
        }
        if (r.status().equals("done")) {
            return;
        }
        for (String d : r.done()) {
            if (!r.modules().contains(d)) {
                LOG.warn("gdpr: Anfrage {}: Modul {} steht in modules_done, aber nicht in modules", id, d);
            }
        }
        for (String m : r.modules()) {
            if (r.done().contains(m)) {
                continue;
            }
            GdprHook h = registry.hook(m);
            if (h == null) {
                // Nicht auf done setzen: ohne den Hook wäre das Modul nicht gelöscht. Retry, falls er wieder da ist.
                LOG.warn("gdpr: Anfrage {}: Modul {} hat keinen Hook, Anfrage bleibt offen", id, m);
                throw new ModuleException("gdpr: Modul '" + m + "' hat keinen Hook, Anfrage " + id + " bleibt offen");
            }
            // Währenddessen hält der Job keine Kernel-Verbindung.
            guarded(m, id, "delete", () -> db.tx(m, r.user(), c -> {
                h.delete(r.user(), r.opts(), c);
                return null;
            }));
            db.kernelTx(c -> {
                try (PreparedStatement p = c.prepareStatement(
                        "UPDATE kernel.gdpr_requests SET modules_done = array_append(modules_done, ?) "
                                + "WHERE id = ? AND NOT (? = ANY(modules_done))")) {
                    p.setString(1, m);
                    p.setObject(2, id);
                    p.setString(3, m);
                    p.executeUpdate();
                }
                return null;
            });
        }
        db.kernelTx(c -> {
            try (PreparedStatement p = c.prepareStatement(
                    "UPDATE kernel.gdpr_requests SET status = 'done', done_at = now() WHERE id = ?")) {
                p.setObject(1, id);
                p.executeUpdate();
            }
            return null;
        });
        try {
            ws.forModule(KERNEL).disconnect(r.user());
        } catch (RuntimeException e) {
            LOG.warn("gdpr: WebSocket-Verbindungen zu Anfrage {} nicht geschlossen", id, e);
        }
        LOG.info("gdpr: Löschanfrage {} erledigt, Module {}", id, r.modules());
    }

    /** {@code null}, wenn es die Anfrage nicht gibt. */
    private static Request load(Connection c, UUID id) throws SQLException {
        try (PreparedStatement p = c.prepareStatement(
                "SELECT user_id, options::text, status, modules, modules_done FROM kernel.gdpr_requests "
                        + "WHERE id = ? AND kind = 'delete'")) {
            p.setObject(1, id);
            try (ResultSet rs = p.executeQuery()) {
                if (!rs.next()) {
                    return null;
                }
                DeleteOptions opts;
                try {
                    opts = MAPPER.readValue(rs.getString(2), DeleteOptions.class);
                } catch (IOException e) {
                    throw new DbException("gdpr: Optionen von " + id + " nicht lesbar");
                }
                List<String> modules = List.of((String[]) rs.getArray(4).getArray());
                Set<String> done = new HashSet<>(Arrays.asList((String[]) rs.getArray(5).getArray()));
                return new Request(rs.getObject(1, UUID.class), opts, rs.getString(3), modules, done);
            }
        }
    }
}
