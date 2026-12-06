package yb.mod.profile;

import yb.kernel.module.Module;
import yb.kernel.module.ModuleContext;

import io.javalin.http.Context;
import yb.kernel.http.Principal;

import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

// Attrappen für auth, media und legal (mod-profile darf kein anderes mod-* kennen). Ihre Tabellen und Ports liegen in
// src/test/resources/db/<modul>/001.sql. Der echte Port legal.record_own_consent wird in mod-legal getestet.

final class StubAuth implements Module {
    @Override public String name() { return "auth"; }

    /** Der Header X-Test-User: <uuid> macht den User aus auth.users zum Principal (unbekannt, gelöscht oder kaputt: keiner). */
    @Override
    public void start(ModuleContext ctx) {
        ctx.principalResolver((Context c) -> {
            String raw = c.header("X-Test-User");
            if (raw == null) {
                return Optional.empty();
            }
            UUID id;
            try {
                id = UUID.fromString(raw);
            } catch (IllegalArgumentException e) {
                return Optional.empty();
            }
            return ctx.db().tx(null, conn -> {
                try (PreparedStatement p = conn.prepareStatement(
                        "SELECT role FROM auth.users WHERE id = ? AND deleted_at IS NULL")) {
                    p.setObject(1, id);
                    try (ResultSet rs = p.executeQuery()) {
                        return rs.next() ? Optional.of(new Principal(id, Set.of(rs.getString(1)))) : Optional.<Principal>empty();
                    }
                }
            });
        });
    }
}

final class StubMedia implements Module {
    @Override public String name() { return "media"; }
    @Override public Set<String> dbPorts() { return Set.of("media.claim(uuid, uuid, text)", "media.file_info(uuid)"); }
    @Override public void start(ModuleContext ctx) { }
}

final class StubLegal implements Module {
    @Override public String name() { return "legal"; }
    @Override public Set<String> dbPorts() { return Set.of("legal.record_own_consent(text[])"); }
    @Override public void start(ModuleContext ctx) { }
}

/** Attrappe von security: Testtabelle blocks und der Port is_blocked (beide Richtungen). */
final class StubSecurity implements Module {
    @Override public String name() { return "security"; }
    @Override public Set<String> dbPorts() { return Set.of("security.is_blocked(uuid, uuid)"); }
    @Override public void start(ModuleContext ctx) { }
}
