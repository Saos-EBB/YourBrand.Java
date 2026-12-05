package yb.kernel.settings;

import java.util.UUID;

/** Die Settings eines Moduls, deklariert mit {@code ctx.setting(name, type, default)}. */
public final class ModuleSettings {

    private final Settings settings;
    private final String module;

    ModuleSettings(Settings settings, String module) {
        this.settings = settings;
        this.module = module;
    }

    /**
     * Der Wert aus der DB, sonst der Default. Alle Aufrufer bekommen dasselbe Objekt aus dem Cache, Typen deshalb
     * unveränderlich wählen (Records, String, Zahlen, {@code List.of}), nie verändern. Gecacht für 5 s, eine andere JVM sieht eine Änderung also spätestens
     * dann. Ein undeklarierter Name ist eine {@code ModuleException}. Passt der Wert in der DB nicht zum Typ,
     * gibt es eine Warnung und den Default.
     */
    public <T> T get(String name) {
        return settings.get(module, name);
    }

    /**
     * Schreibt den Wert in einer eigenen tx des Moduls (also nicht innerhalb von {@code db().tx(...)} aufrufen) und
     * verwirft den Cache-Eintrag dieser JVM. {@code by} ist der User, der es geändert hat, {@code null} für das System.
     * Der Audit-Eintrag entsteht in der DB per Trigger.
     */
    public void set(String name, Object value, UUID by) {
        settings.set(module, name, value, by);
    }
}
