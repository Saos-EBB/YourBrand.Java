package yb.mod.auth;

import io.javalin.http.Context;
import yb.kernel.db.DbException;
import yb.kernel.gdpr.DeleteOptions;
import yb.kernel.gdpr.GdprService;
import yb.kernel.http.ApiError;
import yb.kernel.http.Http;
import yb.kernel.http.Principal;
import yb.kernel.module.ModuleContext;
import yb.kernel.web.Web;

import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * Die Konto-Seite und ihre Aktionen. Jede Abfrage filtert nach der User-Id des Principals, nie nach einer Id aus dem
 * Request allein (kein IDOR). Zustand ändert nur POST. Seiten mit sensiblem Inhalt sind {@code no-store}.
 */
final class AccountRoutes {

    private final ModuleContext ctx;
    private final Login login;
    private final Passwords passwords;
    private final LeakCheck leak;
    private final Cookies cookies;
    private final GdprService gdpr;

    AccountRoutes(ModuleContext ctx, Login login, Passwords passwords, LeakCheck leak, Cookies cookies, GdprService gdpr) {
        this.ctx = ctx;
        this.login = login;
        this.passwords = passwords;
        this.leak = leak;
        this.cookies = cookies;
        this.gdpr = gdpr;
    }

    /** Hash des Session-Cookies dieses Requests (nach dem Resolver gibt es ihn, sonst null). */
    private byte[] sessionHash(Context c) {
        String raw = Cookies.token(c, cookies.sessionName());
        return raw == null ? null : Tokens.hash(raw);
    }

    private static void redirectAccount(Context c) {
        c.header("Cache-Control", "no-store");
        c.status(303).header("Location", "/account");
        c.result("");
    }

    // ---- GET /account ----

    void page(Context c) {
        Principal me = Http.requirePrincipal(c);
        byte[] session = sessionHash(c);
        AuthViews.Account view = ctx.db().tx(null, conn -> {
            String handle = "";
            try (PreparedStatement p = conn.prepareStatement("SELECT handle FROM auth.users WHERE id = ?")) {
                p.setObject(1, me.userId());
                try (ResultSet rs = p.executeQuery()) {
                    if (rs.next()) {
                        handle = rs.getString(1);
                    }
                }
            }
            List<AuthViews.Device> devices = new ArrayList<>();
            try (PreparedStatement p = conn.prepareStatement(
                    "SELECT d.id, d.label, d.last_seen_at, "
                            + "EXISTS (SELECT 1 FROM auth.sessions s WHERE s.device_id = d.id AND s.token_hash = ?) "
                            + "FROM auth.devices d WHERE d.user_id = ? ORDER BY d.created_at, d.id")) {
                p.setBytes(1, session == null ? new byte[0] : session);
                p.setObject(2, me.userId());
                try (ResultSet rs = p.executeQuery()) {
                    while (rs.next()) {
                        devices.add(new AuthViews.Device(rs.getObject(1, UUID.class).toString(), rs.getString(2),
                                rs.getObject(3, OffsetDateTime.class).toString(), rs.getBoolean(4)));
                    }
                }
            }
            return new AuthViews.Account(handle, devices, me.roles().contains("owner"));
        });
        Web.render(c, "auth/account.jte", view);
        c.header("Cache-Control", "no-store");
    }

    // ---- POST /account/devices/{id}/logout ----

    void deviceLogout(Context c) {
        Principal me = Http.requirePrincipal(c);
        UUID device;
        try {
            device = UUID.fromString(c.pathParam("id"));
        } catch (IllegalArgumentException e) {
            throw new ApiError(404, "auth.not_found");
        }
        byte[] session = sessionHash(c);
        boolean[] own = new boolean[1];
        ctx.db().tx(null, conn -> {
            if (session != null) {
                try (PreparedStatement p = conn.prepareStatement(
                        "SELECT 1 FROM auth.sessions WHERE token_hash = ? AND device_id = ? AND user_id = ?")) {
                    p.setBytes(1, session);
                    p.setObject(2, device);
                    p.setObject(3, me.userId());
                    try (ResultSet rs = p.executeQuery()) {
                        own[0] = rs.next();
                    }
                }
            }
            // Nur ein eigenes Gerät: user_id steht in der Bedingung. Die Sessions gehen per Cascade mit.
            try (PreparedStatement p = conn.prepareStatement("DELETE FROM auth.devices WHERE id = ? AND user_id = ?")) {
                p.setObject(1, device);
                p.setObject(2, me.userId());
                if (p.executeUpdate() != 1) {
                    throw new ApiError(404, "auth.not_found");
                }
            }
            return null;
        });
        if (own[0]) {
            cookies.clear(c, cookies.sessionName());
        }
        redirectAccount(c);
    }

    // ---- POST /account/password ----

    void changePassword(Context c) {
        Principal me = Http.requirePrincipal(c);
        login.verifyOwnPassword(me.userId(), c.formParam("old"));
        String password = AuthModule.checkNewPassword(c.formParam("password"), leak);
        byte[] hash = passwords.hash(password);
        byte[] session = sessionHash(c);
        ctx.db().tx(null, conn -> {
            try (PreparedStatement p = conn.prepareStatement(
                    "UPDATE auth.credentials SET secret = ? WHERE user_id = ? AND kind = 'password'")) {
                p.setBytes(1, hash);
                p.setObject(2, me.userId());
                p.executeUpdate();
            }
            // Alle anderen Sessions fallen weg, die aktuelle bleibt.
            try (PreparedStatement p = conn.prepareStatement(
                    "DELETE FROM auth.sessions WHERE user_id = ? AND token_hash <> ?")) {
                p.setObject(1, me.userId());
                p.setBytes(2, session == null ? new byte[0] : session);
                p.executeUpdate();
            }
            // Ein offener Reset-Link darf das neue Passwort nicht wieder überschreiben.
            try (PreparedStatement p = conn.prepareStatement(
                    "UPDATE auth.tokens SET used_at = now() WHERE user_id = ? AND purpose = 'reset' AND used_at IS NULL")) {
                p.setObject(1, me.userId());
                p.executeUpdate();
            }
            return null;
        });
        redirectAccount(c);
    }

    // ---- GET /account/export ----

    void export(Context c) {
        Principal me = Http.requirePrincipal(c);
        byte[] zip = gdpr.export(me.userId());
        c.contentType("application/zip");
        c.header("Content-Disposition", "attachment; filename=\"export.zip\"");
        c.header("Cache-Control", "no-store");
        c.result(zip);
    }

    // ---- POST /account/delete ----

    void delete(Context c) {
        Principal me = Http.requirePrincipal(c);
        login.verifyOwnPassword(me.userId(), c.formParam("password"));
        // Der Owner ist der einzige, der Admins ernennt. Ohne Owner gäbe es keinen Weg zurück (Setup-Token nur ohne Owner).
        if (me.roles().contains("owner")) {
            throw new ApiError(400, "auth.owner_cannot_delete");
        }
        boolean deleteContent = "on".equals(c.formParam("delete_content"));
        // Nicht in einer tx: GdprService legt Anfrage und Job selbst an.
        gdpr.requestDelete(me.userId(), new DeleteOptions(deleteContent));
        ctx.db().tx(null, conn -> {
            // Marker: Login, Reset und Session gelten bis zum Grabstein wie bei einem gelöschten Konto.
            try (PreparedStatement p = conn.prepareStatement(
                    "UPDATE auth.users SET delete_requested_at = coalesce(delete_requested_at, now()) WHERE id = ?")) {
                p.setObject(1, me.userId());
                p.executeUpdate();
            }
            try (PreparedStatement p = conn.prepareStatement("DELETE FROM auth.sessions WHERE user_id = ?")) {
                p.setObject(1, me.userId());
                p.executeUpdate();
            }
            return null;
        });
        cookies.clear(c, cookies.sessionName());
        Web.render(c, "auth/message.jte", new AuthViews.Message("auth.account.delete", "auth.account.deleted", "auth-deleted"));
        c.header("Cache-Control", "no-store");
    }

    // ---- POST /account/admin (Access.role("owner")) ----

    void admin(Context c) {
        String handle = c.formParam("handle");
        String action = c.formParam("action");
        if (!Handles.valid(handle) || !("grant".equals(action) || "revoke".equals(action))) {
            throw new ApiError(400, "auth.admin_invalid");
        }
        String role = "grant".equals(action) ? "admin" : "user";
        int n;
        try {
            // Owner und Gelöschte werden nie getroffen. Der Trigger in der DB sperrt Owner-Wechsel zusätzlich.
            n = ctx.db().tx(null, conn -> {
                try (PreparedStatement p = conn.prepareStatement(
                        "UPDATE auth.users SET role = ? WHERE lower(handle) = lower(?) AND deleted_at IS NULL AND role <> 'owner'"
                                + ("admin".equals(role)
                                        ? " AND verified_at IS NOT NULL AND delete_requested_at IS NULL"
                                                + " AND (banned_until IS NULL OR banned_until <= now())" : ""))) {
                    p.setString(1, role);
                    p.setString(2, handle);
                    return p.executeUpdate();
                }
            });
        } catch (DbException e) {
            throw new ApiError(400, "auth.admin_invalid");
        }
        if (n != 1) {
            throw new ApiError(400, "auth.admin_invalid");
        }
        redirectAccount(c);
    }
}
