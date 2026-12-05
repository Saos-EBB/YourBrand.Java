package yb.mod.auth;

import yb.kernel.module.Module;
import yb.kernel.module.ModuleContext;

import java.util.Set;

/** Ersatz für mod-legal in Tests (die echten Migrationen liegen in src/test/resources/db/legal). */
public final class StubLegal implements Module {

    @Override
    public String name() {
        return "legal";
    }

    @Override
    public Set<String> dbPorts() {
        return Set.of("legal.current_versions()", "legal.record_consent(uuid, text[])");
    }

    @Override
    public void start(ModuleContext ctx) {
    }
}
