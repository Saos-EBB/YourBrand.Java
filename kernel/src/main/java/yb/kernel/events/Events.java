package yb.kernel.events;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import yb.kernel.db.Db;
import yb.kernel.db.DbException;
import yb.kernel.jobs.Jobs;
import yb.kernel.module.ModuleException;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Savepoint;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Events zwischen Modulen. {@link #emit}: synchron in der laufenden tx, auf derselben Verbindung.
 * {@link #later}: ein Job {@code <auslöser>.event} mit {@code {type, payload}} als JSON. Bei der Ausführung läuft
 * jeder Abonnent in seiner eigenen tx unter seiner eigenen Rolle. Wirft einer, wird der ganze Job wiederholt.
 * Event-Typen sind Records. Aufgelöst wird nur über registrierte Typen, nie über freie Klassennamen.
 */
public final class Events {

    static final String JOB = "event";

    /**
     * Ohne Default-Typing: der Zieltyp kommt immer aus {@link #types}. java.time wie beim Job-Serializer,
     * unbekannte Felder werden ignoriert, damit ein geändertes Record wartende Events nicht dauerhaft blockiert.
     */
    private static final ObjectMapper MAPPER = new ObjectMapper()
            .registerModule(new JavaTimeModule())
            .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS)
            .disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES);

    /** Daten des {@code later}-Jobs. */
    record Later(String type, JsonNode payload) {
    }

    private record Subscriber<E extends Record>(String module, EventHandler<E> handler) {
    }

    private final Map<String, Class<? extends Record>> types = new HashMap<>();
    private final Map<Class<?>, List<Subscriber<?>>> subscribers = new HashMap<>();
    private final Jobs jobs;
    private final Db db;
    private boolean started;

    /** Reserviert für jedes aktive Modul den Job {@code <modul>.event}. */
    public Events(Jobs jobs, Db db, Collection<String> modules) {
        this.jobs = jobs;
        this.db = db;
        for (String module : modules) {
            jobs.registerKernelTask(module, module + "." + JOB, Later.class, this::fanOut);
        }
    }

    public synchronized <E extends Record> void on(String module, Class<E> type, EventHandler<E> handler) {
        if (started) {
            throw new ModuleException("Modul '" + module + "': events().on(...) nach dem Start ist nicht erlaubt");
        }
        types.put(type.getName(), type);
        subscribers.computeIfAbsent(type, k -> new ArrayList<>()).add(new Subscriber<>(module, handler));
    }

    /** Ab hier keine neuen Abonnenten mehr. */
    public synchronized void start() {
        started = true;
    }

    /**
     * Synchron in der laufenden tx des Auslösers. Wirft ein Handler, sind die Wirkungen aller Handler dieses emit
     * zurückgerollt (Savepoint), auch wenn der Auslöser die Exception fängt. Fängt er sie nicht, rollt die ganze tx zurück.
     */
    public <E extends Record> void emit(String module, E event) {
        Connection c = Db.currentTx().orElseThrow(() ->
                new DbException("Modul '" + module + "': events().emit(...) geht nur innerhalb von db().tx(...)"));
        List<Subscriber<E>> list = subscribersOf(event);
        if (list.isEmpty()) {
            return;
        }
        Savepoint sp;
        try {
            sp = c.setSavepoint();
        } catch (SQLException e) {
            throw new DbException("Event " + event.getClass().getSimpleName() + ": Savepoint fehlgeschlagen", e);
        }
        String current = module;
        try {
            for (Subscriber<E> s : list) {
                current = s.module();
                s.handler().handle(event, c);
            }
            c.releaseSavepoint(sp);
        } catch (SQLException | RuntimeException e) {
            try {
                c.rollback(sp);
            } catch (SQLException rollbackError) {
                e.addSuppressed(rollbackError);
            }
            if (e instanceof RuntimeException re) {
                throw re;
            }
            throw new DbException("Event " + event.getClass().getSimpleName() + " bei Modul '" + current
                    + "' fehlgeschlagen: " + e.getMessage(), e);
        }
    }

    /** Plant den Job {@code <modul>.event} in der laufenden tx ein. Ohne Abonnenten passiert nichts. */
    public <E extends Record> void later(String module, E event) {
        if (Db.currentTx().isEmpty()) {
            throw new DbException("Modul '" + module + "': events().later(...) geht nur innerhalb von db().tx(...)");
        }
        if (subscribersOf(event).isEmpty()) {
            return;
        }
        Later data = new Later(event.getClass().getName(), MAPPER.valueToTree(event));
        jobs.forModule(module).schedule(module + "." + JOB, UUID.randomUUID().toString(), data, Instant.now());
    }

    /** Jeder Abonnent in eigener tx unter eigener Rolle, nacheinander. Eine Exception lässt den ganzen Job wiederholen. */
    private void fanOut(Later later) {
        Class<? extends Record> type = types.get(later.type());
        if (type == null) {
            throw new DbException("Event-Typ " + later.type() + " ist nicht registriert");
        }
        // Erst lesen, dann zustellen: Ein kaputter Payload erreicht keinen Abonnenten.
        Record event = read(type, later.payload());
        for (Subscriber<?> s : subscribers.get(type)) {
            deliver(s, event);
        }
    }

    private static Record read(Class<? extends Record> type, JsonNode payload) {
        Record event;
        try {
            event = payload == null || payload.isNull() ? null : MAPPER.treeToValue(payload, type);
        } catch (Exception e) {
            throw new DbException("Event " + type.getSimpleName() + " ist nicht lesbar", e);
        }
        if (event == null) {
            throw new DbException("Event " + type.getSimpleName() + " ohne Payload");
        }
        return event;
    }

    @SuppressWarnings("unchecked")
    private <E extends Record> void deliver(Subscriber<E> s, Record raw) {
        E event = (E) raw;
        db.tx(s.module(), null, c -> {
            s.handler().handle(event, c);
            return null;
        });
    }

    @SuppressWarnings("unchecked")
    private <E extends Record> List<Subscriber<E>> subscribersOf(E event) {
        List<Subscriber<?>> list;
        synchronized (this) {
            list = subscribers.getOrDefault(event.getClass(), List.of());
        }
        return (List<Subscriber<E>>) (List<?>) list;
    }
}
