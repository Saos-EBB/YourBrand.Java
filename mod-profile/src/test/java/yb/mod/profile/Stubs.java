package yb.mod.profile;

import yb.kernel.module.Module;
import yb.kernel.module.ModuleContext;

import java.util.Set;

// Attrappen für auth, media und legal (mod-profile darf kein anderes mod-* kennen). Ihre Tabellen und Ports liegen in
// src/test/resources/db/<modul>/001.sql. Der echte Port legal.record_own_consent wird in mod-legal getestet.

final class StubAuth implements Module {
    @Override public String name() { return "auth"; }
    @Override public void start(ModuleContext ctx) { }
}

final class StubMedia implements Module {
    @Override public String name() { return "media"; }
    @Override public Set<String> dbPorts() { return Set.of("media.claim(uuid, uuid, text)"); }
    @Override public void start(ModuleContext ctx) { }
}

final class StubLegal implements Module {
    @Override public String name() { return "legal"; }
    @Override public Set<String> dbPorts() { return Set.of("legal.record_own_consent(text[])"); }
    @Override public void start(ModuleContext ctx) { }
}
