package yb.kernel.module;

import java.util.Set;

/**
 * Ein Modul des Kernels. Wird per {@link java.util.ServiceLoader} gefunden und
 * registriert alles, was es anbietet, selbst in {@link #start(ModuleContext)}.
 */
public interface Module {

    /** Gültiger, unquotierter Postgres-Bezeichner: wird später Schema, Rolle und Migrations-Ordner. */
    String name();

    /** Pflicht: diese Module müssen aktiv sein und starten vorher. */
    default Set<String> requires() {
        return Set.of();
    }

    /** Optional: wenn aktiv, starten sie vorher. */
    default Set<String> uses() {
        return Set.of();
    }

    void start(ModuleContext ctx);
}
