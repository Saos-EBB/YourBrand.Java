package yb.kernel.gdpr;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import yb.kernel.db.Db;
import yb.kernel.jobs.Jobs;
import yb.kernel.module.ModuleException;
import yb.kernel.ws.WebSockets;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Die Hooks der Module. Nur der Kernel hält sie: {@code ModuleContext} ruft {@link #register} mit dem eigenen
 * Modulnamen, Module selbst kommen nie an die Registry. Der Port für andere Module ist {@link GdprService}.
 */
public final class GdprRegistry {

    private static final Logger LOG = LoggerFactory.getLogger(GdprRegistry.class);

    /** Aktive Module in Startreihenfolge. */
    private final List<String> order;
    private final Map<String, GdprHook> hooks = new LinkedHashMap<>();
    private boolean closed;

    public GdprRegistry(List<String> modulesInStartOrder) {
        this.order = List.copyOf(modulesInStartOrder);
    }

    /** Nur in {@code start(ctx)}, höchstens einmal pro Modul. */
    public synchronized void register(String module, GdprHook hook) {
        if (closed) {
            throw new ModuleException("Modul '" + module + "': gdpr(...) nach dem Start ist nicht erlaubt");
        }
        if (hooks.containsKey(module)) {
            throw new ModuleException("Modul '" + module + "': gdpr(...) ist doppelt");
        }
        hooks.put(module, Objects.requireNonNull(hook, "hook"));
    }

    /** Nach dem Start aller Module: keine Registrierung mehr, eine Warnung pro Modul ohne Hook. */
    public synchronized void close() {
        closed = true;
        withoutHook().forEach(m -> LOG.warn("Modul {} hat keinen GdprHook", m));
    }

    /** Erzeugt den Port und registriert den Job {@value Gdpr#JOB}. Einmal, vor dem Start der Module. */
    public GdprService service(Jobs jobs, Db db, WebSockets ws) {
        return new Gdpr(this, jobs, db, ws);
    }

    /** Module mit Hook in Startreihenfolge. */
    synchronized List<String> hooked() {
        List<String> list = new ArrayList<>();
        for (String m : order) {
            if (hooks.containsKey(m)) {
                list.add(m);
            }
        }
        return list;
    }

    synchronized List<String> withoutHook() {
        return order.stream().filter(m -> !hooks.containsKey(m)).toList();
    }

    synchronized GdprHook hook(String module) {
        return hooks.get(module);
    }
}
