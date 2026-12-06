package yb.mod.chat;

import yb.kernel.module.Module;
import yb.kernel.module.ModuleContext;

import java.util.Set;

/** Ersatz für mod-connections (Tabelle {@code connections.accepted} und Port {@code is_accepted} in {@code db/connections/001.sql}). */
public final class StubConnections implements Module {

    @Override
    public String name() {
        return "connections";
    }

    @Override
    public Set<String> dbPorts() {
        return Set.of("connections.is_accepted(uuid, uuid)");
    }

    @Override
    public void start(ModuleContext ctx) {
    }
}
