package yb.mod.connections;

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
 * Ersatz für mod-auth in Tests (die Migrationen liegen in src/test/resources/db/auth). Der Principal kommt aus dem
 * Header {@code X-Test-User: <uuid>}, die Rolle aus {@code auth.users}. Unbekannte, gelöschte und gesperrte User
 * bekommen keinen Principal.
 */
public final class StubAuth implements Module {

    @Override
    public String name() {
        return "auth";
    }

    @Override
    public Set<String> dbPorts() {
        return Set.of("auth.role_of(uuid)", "auth.set_ban(uuid, timestamptz)", "auth.revoke_sessions(uuid)");
    }

    @Override
    public void start(ModuleContext ctx) {
        ctx.principalResolver((Context c) -> {
            String raw = c.header("X-Test-User");
            if (raw == null) {
                return Optional.<Principal>empty();
            }
            UUID id;
            try {
                id = UUID.fromString(raw);
            } catch (IllegalArgumentException e) {
                return Optional.<Principal>empty();
            }
            return ctx.db().tx(null, conn -> {
                try (PreparedStatement p = conn.prepareStatement(
                        "SELECT role FROM auth.users WHERE id = ? AND deleted_at IS NULL "
                                + "AND (banned_until IS NULL OR banned_until <= now())")) {
                    p.setObject(1, id);
                    try (ResultSet rs = p.executeQuery()) {
                        return rs.next() ? Optional.of(new Principal(id, Set.of(rs.getString(1)))) : Optional.<Principal>empty();
                    }
                }
            });
        });
    }
}
