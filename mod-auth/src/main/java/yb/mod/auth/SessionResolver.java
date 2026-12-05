package yb.mod.auth;

import io.javalin.http.Context;
import yb.kernel.http.Principal;
import yb.kernel.http.PrincipalResolver;
import yb.kernel.module.ModuleContext;

import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * Cookie {@code yb_session} → SHA-256 → eine Abfrage über Session, User und Gerät. Kein Cache: Eine Sperre oder das
 * Löschen der Session wirkt beim nächsten Request. {@code last_seen_at} und {@code expires_at} verlängert er höchstens
 * alle 5 Minuten.
 */
final class SessionResolver implements PrincipalResolver {

    private final ModuleContext ctx;
    private final Cookies cookies;

    SessionResolver(ModuleContext ctx, Cookies cookies) {
        this.ctx = ctx;
        this.cookies = cookies;
    }

    @Override
    public Optional<Principal> resolve(Context c) {
        String raw = Cookies.token(c, cookies.sessionName());
        if (raw == null) {
            return Optional.empty();
        }
        byte[] hash = Tokens.hash(raw);
        return ctx.db().tx(null, conn -> {
            UUID user;
            UUID device;
            String role;
            boolean stale;
            try (PreparedStatement p = conn.prepareStatement("""
                    SELECT s.user_id, s.device_id, u.role, s.last_seen_at < now() - interval '5 minutes'
                    FROM auth.sessions s
                    JOIN auth.users u ON u.id = s.user_id
                    JOIN auth.devices d ON d.id = s.device_id
                    WHERE s.token_hash = ? AND s.expires_at > now() AND s.created_at > now() - interval '90 days'
                      AND u.deleted_at IS NULL AND u.delete_requested_at IS NULL AND (u.banned_until IS NULL OR u.banned_until <= now())
                      AND d.confirmed_at IS NOT NULL""")) {
                p.setBytes(1, hash);
                try (ResultSet rs = p.executeQuery()) {
                    if (!rs.next()) {
                        return Optional.<Principal>empty();
                    }
                    user = rs.getObject(1, UUID.class);
                    device = rs.getObject(2, UUID.class);
                    role = rs.getString(3);
                    stale = rs.getBoolean(4);
                }
            }
            if (stale) {
                try (PreparedStatement p = conn.prepareStatement(
                        "UPDATE auth.sessions SET last_seen_at = now(), "
                                + "expires_at = least(now() + interval '30 days', created_at + interval '90 days') "
                                + "WHERE token_hash = ? AND last_seen_at < now() - interval '5 minutes'")) {
                    p.setBytes(1, hash);
                    p.executeUpdate();
                }
                try (PreparedStatement p = conn.prepareStatement("UPDATE auth.devices SET last_seen_at = now() WHERE id = ?")) {
                    p.setObject(1, device);
                    p.executeUpdate();
                }
            }
            return Optional.of(new Principal(user, Set.of(role)));
        });
    }
}
