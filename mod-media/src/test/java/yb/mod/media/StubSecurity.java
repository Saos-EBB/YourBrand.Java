package yb.mod.media;

import yb.kernel.module.Module;
import yb.kernel.module.ModuleContext;

/**
 * Leerer Ersatz für mod-security: media nennt {@code security} in {@code uses()}, und der Kernel verlangt, dass das
 * Modul bekannt ist. Es steht in keiner {@code modules}-Liste der Test-Mandanten, ist also nie aktiv.
 */
public final class StubSecurity implements Module {

    @Override
    public String name() {
        return "security";
    }

    @Override
    public void start(ModuleContext ctx) {
    }
}
