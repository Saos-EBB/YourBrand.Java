package yb.mod.connections;

import yb.kernel.module.Module;
import yb.kernel.module.ModuleContext;

import java.util.Set;

/** Ersatz für mod-profile (Tabelle {@code profile.cards} und View {@code profile.card} in {@code db/profile/001.sql}). */
public final class StubProfile implements Module {

    @Override
    public String name() {
        return "profile";
    }

    @Override
    public Set<String> dbPorts() {
        return Set.of("profile.card");
    }

    @Override
    public void start(ModuleContext ctx) {
    }
}
