package yb.mod.discover;

import yb.kernel.module.Module;
import yb.kernel.module.ModuleContext;

import java.util.Set;

/** Ersatz für mod-connections (Tabellen und Ports in {@code src/test/resources/db/connections/001.sql}, Tabellennamen in der ersten Zeile). */
public final class StubConnections implements Module {

    @Override
    public String name() {
        return "connections";
    }

    @Override
    public Set<String> dbPorts() {
        return Set.of("connections.request(uuid, uuid)", "connections.related_ids(uuid)",
                "connections.is_accepted(uuid, uuid)");
    }

    @Override
    public void start(ModuleContext ctx) {
    }
}
