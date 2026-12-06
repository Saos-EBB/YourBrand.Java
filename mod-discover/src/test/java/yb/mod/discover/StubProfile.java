package yb.mod.discover;

import yb.kernel.module.Module;
import yb.kernel.module.ModuleContext;

import java.util.Set;

/** Ersatz für mod-profile (Tabellen und Ports in {@code src/test/resources/db/profile/001.sql}, Tabellennamen in der ersten Zeile). */
public final class StubProfile implements Module {

    @Override
    public String name() {
        return "profile";
    }

    @Override
    public Set<String> dbPorts() {
        return Set.of("profile.card", "profile.nearby(uuid, integer)", "profile.interests_of(uuid)");
    }

    @Override
    public void start(ModuleContext ctx) {
    }
}
