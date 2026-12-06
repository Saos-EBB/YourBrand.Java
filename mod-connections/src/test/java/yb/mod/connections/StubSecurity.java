package yb.mod.connections;

import yb.kernel.module.Module;
import yb.kernel.module.ModuleContext;

import java.util.Set;

/** Ersatz für mod-security (Tabelle und Port in {@code src/test/resources/db/security/001.sql}). */
public final class StubSecurity implements Module {

    @Override
    public String name() {
        return "security";
    }

    @Override
    public Set<String> dbPorts() {
        return Set.of("security.is_blocked(uuid, uuid)");
    }

    @Override
    public void start(ModuleContext ctx) {
    }
}
