package yb.mod.media;

import yb.kernel.module.Module;
import yb.kernel.module.ModuleContext;

import java.util.Set;

/**
 * Ersatz für mod-security (mod-media darf es nicht kennen). Media nennt {@code security} in {@code uses()}, und der
 * Kernel verlangt, dass das Modul bekannt ist. Steht es nicht in der {@code modules}-Liste des Test-Mandanten, ist es
 * inaktiv. Ist es aktiv, bietet es {@code security.create_case} mit derselben Signatur wie das echte Modul an
 * (Tabelle und Funktion in {@code src/test/resources/db/security/001.sql}).
 */
public final class StubSecurity implements Module {

    @Override
    public String name() {
        return "security";
    }

    @Override
    public Set<String> dbPorts() {
        return Set.of("security.create_case(text, text, text, uuid, uuid, uuid, jsonb)");
    }

    @Override
    public void start(ModuleContext ctx) {
    }
}
