package yb.kernel.settings;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.MapperFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.databind.cfg.CoercionAction;
import com.fasterxml.jackson.databind.cfg.CoercionInputShape;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.fasterxml.jackson.databind.type.LogicalType;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import yb.kernel.db.Db;
import yb.kernel.db.DbException;
import yb.kernel.module.ModuleException;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * Live-Settings aller Module in {@code kernel.settings}. Module deklarieren beim Start Name, Typ und Default.
 * {@code get} liest über den Kernel-Pool (darf alle Settings lesen) mit Cache, {@code set} schreibt in einer
 * eigenen tx des Moduls. Jede Änderung landet per Trigger in {@code kernel.settings_audit}.
 */
public final class Settings {

    static final Pattern NAME = Pattern.compile("^[a-z][a-z0-9_.]{1,60}$");
    /** Reicht für zwei JVMs bei Blue-Green: Die andere sieht eine Änderung nach höchstens 5 s. */
    static final Duration TTL = Duration.ofSeconds(5);

    private static final Logger LOG = LoggerFactory.getLogger(Settings.class);
    /** Streng: "5" wird kein Integer, 1.5 kein Integer, 5 kein String. Ein falscher Typ ergibt den Default. */
    private static final ObjectMapper MAPPER = JsonMapper.builder()
            .addModule(new JavaTimeModule())
            .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS)
            .disable(MapperFeature.ALLOW_COERCION_OF_SCALARS)
            .disable(DeserializationFeature.ACCEPT_FLOAT_AS_INT)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .withCoercionConfig(LogicalType.Textual, c -> c
                    .setCoercion(CoercionInputShape.Integer, CoercionAction.Fail)
                    .setCoercion(CoercionInputShape.Float, CoercionAction.Fail)
                    .setCoercion(CoercionInputShape.Boolean, CoercionAction.Fail))
            .build();

    private record Declared(Class<?> type, Object defaultValue) {
    }

    private record Key(String module, String name) {
    }

    private final Db db;
    private final Map<Key, Declared> declared = new HashMap<>();
    /** Nach {@link #start} unveränderlich, damit {@code get} ohne Lock nachschlägt. */
    private volatile Map<Key, Declared> live = Map.of();
    /**
     * {@code get} lädt in {@code cache.get(key, loader)}, also unter dem Lock des Eintrags. Ein {@code invalidate}
     * nach {@code set} wartet deshalb auf ein laufendes Laden und entfernt danach auch dessen (alten) Wert.
     */
    private final Cache<Key, Object> cache = Caffeine.newBuilder().expireAfterWrite(TTL).build();
    private boolean started;

    public Settings(Db db) {
        this.db = db;
    }

    /** Deklariert ein Setting. Nur in {@code start(ctx)}, je Modul und Name einmal. */
    public synchronized <T> void declare(String module, String name, Class<T> type, T defaultValue) {
        if (started) {
            throw new ModuleException("Modul '" + module + "': setting() nach dem Start ist nicht erlaubt, nur in start(ctx)");
        }
        if (name == null || !NAME.matcher(name).matches()) {
            throw new ModuleException("Modul '" + module + "': Setting-Name '" + name + "' muss auf " + NAME.pattern() + " passen");
        }
        Objects.requireNonNull(type, "type");
        if (type.isPrimitive()) {
            throw new ModuleException("Modul '" + module + "': Setting " + name + " braucht den Wrapper-Typ, nicht "
                    + type.getName());
        }
        if (!type.isInstance(defaultValue)) {
            throw new ModuleException("Modul '" + module + "': Default von Setting " + name + " muss ein "
                    + type.getSimpleName() + " und nicht null sein");
        }
        if (declared.putIfAbsent(new Key(module, name), new Declared(type, defaultValue)) != null) {
            throw new ModuleException("Modul '" + module + "': Setting " + name + " ist doppelt");
        }
    }

    /** Nach dem Start aller Module: keine Deklarationen mehr. */
    public synchronized void start() {
        started = true;
        live = Map.copyOf(declared);
    }

    /** Der Zugang eines Moduls. */
    public ModuleSettings forModule(String module) {
        return new ModuleSettings(this, module);
    }

    /** Siehe {@link ModuleSettings#get}. */
    @SuppressWarnings("unchecked")
    <T> T get(String module, String name) {
        Key key = new Key(module, name);
        Declared d = declaration(key);
        return (T) cache.get(key, k -> load(k, d));
    }

    /** Siehe {@link ModuleSettings#set}. */
    void set(String module, String name, Object value, UUID by) {
        Key key = new Key(module, name);
        Declared d = declaration(key);
        if (!d.type().isInstance(value)) {
            throw new ModuleException("Modul '" + module + "': Setting " + name + " muss ein " + d.type().getSimpleName()
                    + " und nicht null sein");
        }
        String json;
        try {
            json = MAPPER.writeValueAsString(value);
        } catch (JsonProcessingException e) {
            throw new ModuleException("Modul '" + module + "': Setting " + name + " ist nicht als JSON speicherbar", e);
        }
        // updated_at und updated_by (= by, über app.user_id der tx) setzt der Trigger settings_stamp.
        try {
            db.tx(module, by, c -> {
                try (PreparedStatement p = c.prepareStatement("""
                        INSERT INTO kernel.settings (module, key, value) VALUES (?, ?, ?::jsonb)
                        ON CONFLICT (module, key) DO UPDATE SET value = EXCLUDED.value""")) {
                    p.setString(1, module);
                    p.setString(2, name);
                    p.setString(3, json);
                    p.executeUpdate();
                }
                return null;
            });
        } finally {
            // Auch wenn der Commit beim Server ankam und erst die Antwort fehlte.
            cache.invalidate(key);
        }
    }

    private Declared declaration(Key key) {
        Declared d = live.get(key);
        if (d == null) {
            throw new ModuleException("Modul '" + key.module() + "': Setting " + key.name() + " ist nicht deklariert");
        }
        return d;
    }

    /** Wert aus der DB, sonst der Default. Passt der gespeicherte Wert nicht zum Typ: Warnung und Default. */
    private Object load(Key key, Declared d) {
        String json = read(key);
        if (json == null) {
            return d.defaultValue();
        }
        try {
            Object value = MAPPER.readValue(json, d.type());
            if (value != null) {
                return value;
            }
        } catch (JsonProcessingException e) {
            // unten: Default
        }
        LOG.warn("Setting {}.{}: Wert in der DB passt nicht zu {}, verwendet wird der Default", key.module(), key.name(),
                d.type().getSimpleName());
        return d.defaultValue();
    }

    private String read(Key key) {
        try (Connection c = db.kernelDataSource().getConnection()) {
            try (PreparedStatement p = c.prepareStatement(
                    "SELECT value::text FROM kernel.settings WHERE module = ? AND key = ?")) {
                p.setString(1, key.module());
                p.setString(2, key.name());
                try (ResultSet rs = p.executeQuery()) {
                    return rs.next() ? rs.getString(1) : null;
                }
            } finally {
                c.rollback(); // Kernel-Pool hat autoCommit=false, gelesen wurde nur
            }
        } catch (SQLException e) {
            throw new DbException("Setting " + key.module() + "." + key.name() + " nicht lesbar: " + e.getMessage(), e);
        }
    }
}
