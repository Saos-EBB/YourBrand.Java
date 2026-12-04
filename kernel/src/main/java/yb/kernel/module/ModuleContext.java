package yb.kernel.module;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import yb.kernel.db.ModuleDb;

import java.util.Optional;

/**
 * Was ein Modul in {@link Module#start(ModuleContext)} vom Kernel bekommt.
 * Bewusst eine Klasse und kein Interface: es gibt genau eine Implementierung.
 */
public final class ModuleContext {

    private final String moduleName;
    private final JsonNode config;
    private final Ports ports;
    private final ModuleDb db;

    /** Wird nur vom Kernel erzeugt. {@code config} darf null sein, wenn tenant.json keinen Block hat. */
    public ModuleContext(String moduleName, JsonNode config, Ports ports, ModuleDb db) {
        this.moduleName = moduleName;
        this.config = config == null ? JsonNodeFactory.instance.objectNode() : config;
        this.ports = ports;
        this.db = db;
    }

    public String moduleName() {
        return moduleName;
    }

    /** Der eigene Block aus tenant.json, nie {@code null} (fehlt er: leeres Objekt). */
    public JsonNode config() {
        return config;
    }

    /** Daten nur über {@code db().tx(...)}: läuft unter der Rolle dieses Moduls. */
    public ModuleDb db() {
        return db;
    }

    public <P> void provide(Class<P> port, P impl) {
        ports.provide(moduleName, port, impl);
    }

    /** Der Port muss angeboten sein, sonst {@link ModuleException}. */
    public <P> P port(Class<P> port) {
        return ports.port(moduleName, port);
    }

    public <P> Optional<P> optionalPort(Class<P> port) {
        return ports.optionalPort(port);
    }
}
