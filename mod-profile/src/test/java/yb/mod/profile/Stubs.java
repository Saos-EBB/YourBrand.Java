package yb.mod.profile;

import yb.kernel.module.Module;
import yb.kernel.module.ModuleContext;

import java.util.Set;

/**
 * Attrappen für auth, media und legal (mod-profile darf kein anderes mod-* kennen). Ihre Tabellen und Ports liegen in
 * {@code src/test/resources/db/<modul>/001.sql}.
 */
final class Stubs {

    private Stubs() {
    }

    record Stub(String name, Set<String> dbPorts) implements Module {
        @Override
        public void start(ModuleContext ctx) {
        }
    }

    static Stub auth() {
        return new Stub("auth", Set.of());
    }

    static Stub media() {
        return new Stub("media", Set.of("media.claim(uuid, uuid, text)"));
    }

    static Stub legal() {
        return new Stub("legal", Set.of("legal.record_consent(uuid, text[])"));
    }
}
