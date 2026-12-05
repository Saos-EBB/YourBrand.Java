package yb.kernel.module;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Pattern;

/** Prüft gefundene Module gegen die aktive Liste und berechnet die Startreihenfolge. */
public final class ModuleLoader {

    /** Gültiger unquotierter Postgres-Bezeichner: der Name wird Schema, Rolle und Migrations-Ordner. */
    public static final Pattern NAME = Pattern.compile("^[a-z][a-z0-9_]{1,30}$");
    /** {@code kernel} ist das Kernel-Schema, {@code user} das Präfix der WS-Räume {@code user:<uuid>}, {@code http}, {@code ws} und {@code storage}
     * sind Text-Präfixe des Kernels. */
    private static final Set<String> RESERVED = Set.of("kernel", "user", "http", "ws", "storage", "ext", "public", "information_schema", "postgres");

    private ModuleLoader() {
    }

    /** Startreihenfolge der aktiven Module: topologisch, bei Gleichstand alphabetisch. */
    public static List<Module> resolve(List<String> active, Iterable<Module> found) {
        Map<String, Module> byName = new HashMap<>();
        for (Module m : found) {
            String name = m.name();
            if (name == null || !NAME.matcher(name).matches()) {
                throw new ModuleException("Modulname '" + name + "' (" + m.getClass().getName()
                        + ") muss auf " + NAME.pattern() + " passen");
            }
            if (RESERVED.contains(name) || name.startsWith("pg_") || name.startsWith("yb_")) {
                throw new ModuleException("Modulname '" + name + "' ist reserviert (" + m.getClass().getName() + ")");
            }
            Module other = byName.putIfAbsent(name, m);
            if (other != null) {
                throw new ModuleException("Modulname '" + name + "' ist doppelt: "
                        + other.getClass().getName() + " und " + m.getClass().getName());
            }
        }

        // Ein JAR enthält alle Module: ein unbekannter Name in requires/uses ist ein Tippfehler.
        for (Module m : byName.values()) {
            checkKnown(m, "requires", m.requires(), byName);
            checkKnown(m, "uses", m.uses(), byName);
        }

        Set<String> activeSet = new HashSet<>(active);
        Map<String, Set<String>> deps = new HashMap<>();
        for (String name : active) {
            Module m = byName.get(name);
            if (m == null) {
                throw new ModuleException("Modul " + name + " steht in tenant.json, ist aber nicht im JAR");
            }
            for (String required : new TreeSet<>(m.requires())) {
                if (!activeSet.contains(required)) {
                    throw new ModuleException(name + " braucht " + required + ", " + required + " ist nicht aktiv");
                }
            }
            Set<String> d = new HashSet<>(m.requires());
            for (String used : m.uses()) {
                if (activeSet.contains(used)) {
                    d.add(used);
                }
            }
            deps.put(name, d);
        }

        return sort(deps).stream().map(byName::get).toList();
    }

    private static void checkKnown(Module m, String field, Set<String> names, Map<String, Module> byName) {
        for (String name : new TreeSet<>(names)) {
            if (!byName.containsKey(name)) {
                throw new ModuleException(m.name() + " nennt " + name + " in " + field + ", " + name + " existiert nicht");
            }
        }
    }

    /** Kahn-Algorithmus; von allen startbereiten Modulen kommt das alphabetisch erste zuerst. */
    private static List<String> sort(Map<String, Set<String>> deps) {
        List<String> order = new ArrayList<>();
        Set<String> started = new HashSet<>();
        TreeSet<String> waiting = new TreeSet<>(deps.keySet());
        while (!waiting.isEmpty()) {
            String next = waiting.stream()
                    .filter(n -> started.containsAll(deps.get(n)))
                    .findFirst()
                    .orElseThrow(() -> new ModuleException(
                            "Zyklus in den Modul-Abhängigkeiten: " + String.join(", ", inCycle(waiting, deps))));
            waiting.remove(next);
            started.add(next);
            order.add(next);
        }
        return order;
    }

    /** Entfernt aus den blockierten Modulen alle, die nur hinter einem Zyklus hängen, aber nicht in ihm. */
    private static Set<String> inCycle(Set<String> blocked, Map<String, Set<String>> deps) {
        Set<String> cycle = new TreeSet<>(blocked);
        boolean changed = true;
        while (changed) {
            changed = cycle.removeIf(n -> cycle.stream().noneMatch(other -> deps.get(other).contains(n)));
        }
        return cycle;
    }
}
