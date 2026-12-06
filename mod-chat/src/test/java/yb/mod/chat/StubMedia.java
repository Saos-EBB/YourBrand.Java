package yb.mod.chat;

import yb.kernel.module.Module;
import yb.kernel.module.ModuleContext;

import java.util.Set;

/** Ersatz für mod-media (Tabellen {@code files}, {@code shares} und die Ports in {@code db/media/001.sql}). */
public final class StubMedia implements Module {

    @Override
    public String name() {
        return "media";
    }

    @Override
    public Set<String> dbPorts() {
        return Set.of("media.claim(uuid, uuid, text)", "media.file_info(uuid)", "media.share(uuid, uuid)", "media.unshare(uuid, uuid)");
    }

    @Override
    public void start(ModuleContext ctx) {
    }
}
