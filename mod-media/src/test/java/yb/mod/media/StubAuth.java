package yb.mod.media;

import io.javalin.http.Context;
import yb.kernel.http.Principal;
import yb.kernel.module.Module;
import yb.kernel.module.ModuleContext;

import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * Ersatz für mod-auth in Tests (die Tabelle liegt in src/test/resources/db/auth/001.sql). Der Header
 * {@code X-Test-User: <uuid>} macht den User aus {@code auth.users} zum Principal, unbekannte und gelöschte User
 * (und kaputte Werte) ergeben keinen. Tests legen User per Superuser-INSERT an.
 */
public final class StubAuth implements Module {

    @Override
    public String name() {
        return "auth";
    }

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
