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

    /**
     * DB-Objekte, die dieses Modul anderen anbietet: Funktionen {@code schema.name(argtyp, …)} mit der exakten
     * Postgres-Signatur, Views {@code schema.name}. Das Schema ist der eigene Modulname. Funktionen müssen
     * SECURITY DEFINER mit festem search_path sein und dürfen für PUBLIC nicht ausführbar sein, Views brauchen
     * {@code security_barrier}. Der Kernel prüft das beim Start.
     */
    default Set<String> dbPorts() {
        return Set.of();
    }

    /**
     * DB-Objekte anderer Module (aus deren {@link #dbPorts()}), die dieses Modul benutzt. Das Modul des Objekts muss
     * in {@link #requires()} oder {@link #uses()} stehen. Der Kernel vergibt die Rechte beim Start und nimmt sie zurück,
     * wenn der Eintrag entfällt. Ein Eintrag für ein inaktives {@code uses}-Modul wird übersprungen.
     */
    default Set<String> dbUses() {
        return Set.of();
    }

    void start(ModuleContext ctx);
}
