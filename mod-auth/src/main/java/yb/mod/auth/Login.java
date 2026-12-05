package yb.mod.auth;

import io.javalin.http.Context;
import yb.kernel.db.DbException;
import yb.kernel.http.ApiError;
import yb.kernel.http.Http;
import yb.kernel.module.ModuleContext;
import yb.kernel.web.Web;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.util.Locale;
import java.util.UUID;

/**
 * Login, Gerätebestätigung und Logout. Reihenfolge im Login: Rate-Limit, User suchen, Passwort prüfen (bei unbekanntem
 * User gegen einen Dummy-Hash), erst danach Sperre, Verifizierung und Gerät. So erfährt nur der Inhaber des Passworts
 * etwas über den Zustand des Kontos.
 */
final class Login {

    static final int IP_PER_10_MIN = 20;
    static final int ACCOUNT_PER_15_MIN = 5;
    static final int MAX_LOGIN = 254;
    private static final int MAX_LABEL = 100;

    private final ModuleContext ctx;
    private final Accounts accounts;
    private final Passwords passwords;
    private final Cookies cookies;
    private final String origin;
    private final String lang;
    private final boolean devTrust;
    private final byte[] dummyHash;
    private final Limiter ipLimit = new Limiter(IP_PER_10_MIN, Duration.ofMinutes(10));
    private final Limiter accountLimit = new Limiter(ACCOUNT_PER_15_MIN, Duration.ofMinutes(15));
    /** Falsche Passwörter bei "Passwort ändern" und "Konto löschen": eigener Schlüssel, getrennt vom Login-Limit. */
    private final Limiter ownPasswordLimit = new Limiter(ACCOUNT_PER_15_MIN, Duration.ofMinutes(15));
    /** Höchstens eine erneute Verify-Mail pro User und Stunde (pro JVM). */
    private final Limiter verifyMails = new Limiter(1, Duration.ofHours(1));

    Login(ModuleContext ctx, Accounts accounts, Passwords passwords, Cookies cookies, String origin, String lang,
          boolean devTrust) {
        this.ctx = ctx;
        this.accounts = accounts;
        this.passwords = passwords;
        this.cookies = cookies;
        this.origin = origin;
        this.lang = lang;
        this.devTrust = devTrust;
        this.dummyHash = passwords.dummyHash();
    }

    private record Found(UUID id, boolean verified, boolean banned, byte[] secret, byte[] emailEnc) {
    }

    /** Das Ergebnis einer gestarteten Session: das neue Token und ob dafür ein anderes Gerät abgemeldet wurde. */
    private record Started(String token, boolean removedDevice) {
    }

    // ---- POST /login ----

    void login(Context c) {
        if (!ipLimit.tryAcquire(Limiter.ipKey(Http.clientIp(c)))) {
            throw new ApiError(429, "auth.rate_limited");
        }
        // Eine mitgeschickte alte Session fällt immer weg, egal wie der Login ausgeht.
        dropPresentedSession(c);
        String rawLogin = c.formParam("login");
        String login = rawLogin == null ? "" : rawLogin.strip();
        if (login.length() > MAX_LOGIN) {
            login = "";
        }
        String password = c.formParam("password");
        // Zu lange Passwörter (nie gültig, Registrierung erlaubt höchstens 128) laufen trotzdem durch dieselbe
        // Prüfung, damit die Zeit gleich bleibt, gelten aber nie als richtig.
        boolean unusable = password == null || password.codePointCount(0, password.length()) > AuthModule.MAX_PASSWORD;
        if (password == null || unusable) {
            password = "x";
        }

        Found user = find(login);
        String accountKey = user != null ? user.id().toString() : "n:" + login.toLowerCase(Locale.ROOT);
        String deviceRaw = Cookies.token(c, cookies.deviceName());
        // Das Account-Limit zählt nur falsche Passwörter. Wer von einem bestätigten Gerät dieses Users kommt, ist davon
        // nicht betroffen: Sonst könnte ein Fremder mit 5 Fehlversuchen den Inhaber aussperren. Das IP-Limit gilt immer.
        // Der Versuch wird vor dem (langsamen) Hash reserviert und bei Erfolg zurückgegeben. Sonst kämen parallele
        // Requests alle an der Prüfung vorbei, bevor einer zählt.
        boolean reserved = accountLimit.tryAcquire(accountKey);
        if (!reserved) {
            accountLimit.release(accountKey);
            if (!(user != null && trustedDevice(user.id(), deviceRaw))) {
                throw new ApiError(429, "auth.rate_limited");
            }
        }
        boolean ok = passwords.verify(password, user != null ? user.secret() : dummyHash);
        if (user == null || !ok || unusable) {
            if (!reserved) {
                accountLimit.hit(accountKey);
            }
            throw new ApiError(401, "auth.bad_credentials");
        }
        if (reserved) {
            accountLimit.release(accountKey);
        }
        if (user.banned()) {
            throw new ApiError(403, "auth.banned");
        }
        if (!user.verified()) {
            resendVerify(user);
            throw new ApiError(403, "auth.not_verified");
        }

        Outcome out;
        try {
            out = ctx.db().tx(null, conn -> decideDevice(conn, user, deviceRaw, c));
        } catch (DbException e) {
            ApiError mapped = sessionError(e);
            throw mapped != null ? mapped : e;
        }
        if (out.deviceToken() != null) {
            cookies.set(c, cookies.deviceName(), out.deviceToken(), Cookies.DEVICE_MAX_AGE);
        }
        if (out.started() == null) {
            // Gerät noch unbestätigt: eine evtl. alte Session-Cookie-Angabe bleibt wirkungslos, löschen schadet nicht.
            Web.render(c, "auth/checkmail.jte", new AuthViews.Message("auth.checkmail.title", "auth.checkmail.text"));
            c.header("Cache-Control", "no-store");
            return;
        }
        respondStarted(c, out.started());
    }

    /** Ergebnis der Gerätestufe: Geräte-Cookie (neu oder bestehend, null wenn keins) und ggf. die gestartete Session. */
    private record Outcome(String deviceToken, Started started) {
    }

    private Outcome decideDevice(Connection conn, Found user, String deviceRaw, Context c)
            throws SQLException {
        UUID deviceId = null;
        boolean confirmed = false;
        if (deviceRaw != null) {
            try (PreparedStatement p = conn.prepareStatement(
                    "SELECT id, confirmed_at IS NOT NULL FROM auth.devices WHERE token_hash = ? AND user_id = ?")) {
                p.setBytes(1, Tokens.hash(deviceRaw));
                p.setObject(2, user.id());
                try (ResultSet rs = p.executeQuery()) {
                    if (rs.next()) {
                        deviceId = rs.getObject(1, UUID.class);
                        confirmed = rs.getBoolean(2);
                    }
                }
            }
        }
        String deviceToken = deviceId == null ? null : deviceRaw;
        if (deviceId == null) {
            // Kein Cookie oder ein Cookie, das zu diesem User nicht gehört: immer ein neues Gerät mit neuem Cookie.
            deviceToken = Tokens.generate();
            try (PreparedStatement p = conn.prepareStatement(
                    "INSERT INTO auth.devices (user_id, token_hash, label, confirmed_at) "
                            + "VALUES (?, ?, ?, CASE WHEN ? THEN now() END) RETURNING id")) {
                p.setObject(1, user.id());
                p.setBytes(2, Tokens.hash(deviceToken));
                p.setString(3, label(c.userAgent()));
                p.setBoolean(4, devTrust);
                try (ResultSet rs = p.executeQuery()) {
                    rs.next();
                    deviceId = rs.getObject(1, UUID.class);
                }
            }
            confirmed = devTrust;
        }
        if (!confirmed) {
            sendDeviceMail(conn, user, deviceId);
            return new Outcome(deviceToken, null);
        }
        return new Outcome(deviceToken, startSession(conn, user.id(), deviceId));
    }

    /** Neues Device-Token (30 min) für das Gerät, ältere offene Tokens des Geräts verfallen, Mail per Job. */
    private void sendDeviceMail(Connection conn, Found user, UUID deviceId) throws SQLException {
        try (PreparedStatement p = conn.prepareStatement(
                "DELETE FROM auth.tokens WHERE device_id = ? AND purpose = 'device' AND used_at IS NULL")) {
            p.setObject(1, deviceId);
            p.executeUpdate();
        }
        String token = Tokens.generate();
        try (PreparedStatement p = conn.prepareStatement(
                "INSERT INTO auth.tokens (token_hash, user_id, device_id, purpose, expires_at) "
                        + "VALUES (?, ?, ?, 'device', now() + interval '30 minutes')")) {
            p.setBytes(1, Tokens.hash(token));
            p.setObject(2, user.id());
            p.setObject(3, deviceId);
            p.executeUpdate();
        }
        accounts.scheduleMail(MailJob.DEVICE, email(user), origin + "/device/confirm?token=" + token);
    }

    /**
     * Neue Session mit neuem Token (gegen Session-Fixation). Die Eviction (höchstens 2 Geräte) macht {@code auth.start_session}.
     */
    private Started startSession(Connection conn, UUID user, UUID device) throws SQLException {
        String token = Tokens.generate();
        UUID removed;
        try (PreparedStatement p = conn.prepareStatement("SELECT auth.start_session(?, ?, ?, interval '30 days')")) {
            p.setObject(1, user);
            p.setObject(2, device);
            p.setBytes(3, Tokens.hash(token));
            try (ResultSet rs = p.executeQuery()) {
                rs.next();
                removed = rs.getObject(1, UUID.class);
            }
        }
        try (PreparedStatement p = conn.prepareStatement("UPDATE auth.devices SET last_seen_at = now() WHERE id = ?")) {
            p.setObject(1, device);
            p.executeUpdate();
        }
        try (PreparedStatement p = conn.prepareStatement(
                "UPDATE auth.credentials SET last_used_at = now() WHERE user_id = ? AND kind = 'password'")) {
            p.setObject(1, user);
            p.executeUpdate();
        }
        return new Started(token, removed != null);
    }

    private void respondStarted(Context c, Started s) {
        cookies.set(c, cookies.sessionName(), s.token(), Cookies.SESSION_MAX_AGE);
        if (s.removedDevice()) {
            // Ein anderes Gerät wurde abgemeldet: Hinweis statt Redirect (keine Flash-Nachrichten im Kernel).
            Web.render(c, "auth/deviceremoved.jte", new AuthViews.Message("auth.deviceremoved.title", "auth.deviceremoved.text"));
            c.header("Cache-Control", "no-store");
            return;
        }
        c.header("Cache-Control", "no-store");
        c.status(303).header("Location", "/");
        c.result("");
    }

    /** Löscht die Session, die der Request mitbringt (falls es sie gibt). Nur das eigene Token trifft eine Zeile. */
    private void dropPresentedSession(Context c) {
        String raw = Cookies.token(c, cookies.sessionName());
        if (raw == null) {
            return;
        }
        ctx.db().tx(null, conn -> {
            try (PreparedStatement p = conn.prepareStatement("DELETE FROM auth.sessions WHERE token_hash = ?")) {
                p.setBytes(1, Tokens.hash(raw));
                p.executeUpdate();
            }
            return null;
        });
    }

    /** Gehört das Geräte-Cookie zu einem bestätigten Gerät dieses Users? */
    private boolean trustedDevice(UUID user, String deviceRaw) {
        if (deviceRaw == null) {
            return false;
        }
        return ctx.db().tx(null, conn -> {
            try (PreparedStatement p = conn.prepareStatement(
                    "SELECT 1 FROM auth.devices WHERE token_hash = ? AND user_id = ? AND confirmed_at IS NOT NULL")) {
                p.setBytes(1, Tokens.hash(deviceRaw));
                p.setObject(2, user);
                try (ResultSet rs = p.executeQuery()) {
                    return rs.next();
                }
            }
        });
    }

    /**
     * Fehler aus {@code auth.start_session}, wenn sich der User zwischen Passwortprüfung und Start geändert hat:
     * YB001 gesperrt, YB002 nicht bestätigt, YB003 unbekannt oder gelöscht. Sonst null.
     */
    static ApiError sessionError(Throwable t) {
        for (; t != null; t = t.getCause()) {
            if (t instanceof SQLException s && s.getSQLState() != null) {
                switch (s.getSQLState()) {
                    case "YB001":
                        return new ApiError(403, "auth.banned");
                    case "YB002":
                        return new ApiError(403, "auth.not_verified");
                    case "YB003":
                        return new ApiError(401, "auth.bad_credentials");
                    default:
                        break;
                }
            }
        }
        return null;
    }

    /**
     * Prüft das aktuelle Passwort eines angemeldeten Users (Passwort ändern, Konto löschen). Ein falsches Passwort
     * zählt in einem eigenen Limit (Schlüssel {@code own:<id>}, 5 pro 15 min, {@code 429 auth.rate_limited} danach):
     * Eine gestohlene Session ist so kein Passwort-Orakel ohne Bremse, sperrt aber den Login des Inhabers nicht, und
     * Login-Angriffe blockieren nicht die Passwortänderung des Angemeldeten. Der Versuch wird vor dem Hash reserviert (parallele Requests).
     */
    void verifyOwnPassword(UUID user, String password) {
        String key = "own:" + user;
        if (!ownPasswordLimit.tryAcquire(key)) {
            ownPasswordLimit.release(key);
            throw new ApiError(429, "auth.rate_limited");
        }
        byte[] secret = ctx.db().tx(null, conn -> {
            try (PreparedStatement p = conn.prepareStatement(
                    "SELECT secret FROM auth.credentials WHERE user_id = ? AND kind = 'password'")) {
                p.setObject(1, user);
                try (ResultSet rs = p.executeQuery()) {
                    return rs.next() ? rs.getBytes(1) : null;
                }
            }
        });
        boolean usable = password != null && password.codePointCount(0, password.length()) <= AuthModule.MAX_PASSWORD;
        // Immer eine Hash-Prüfung, auch bei unbrauchbarer Eingabe oder fehlendem Credential: gleiche Zeit.
        boolean ok = passwords.verify(usable ? password : "x", secret != null ? secret : dummyHash);
        if (!ok || !usable || secret == null) {
            throw new ApiError(400, "auth.bad_credentials");
        }
        ownPasswordLimit.release(key);
    }

    // ---- Suche, Mail ----

    private Found find(String login) {
        boolean byEmail = login.indexOf('@') >= 0;
        String where = byEmail ? "u.email_hash = ?" : "lower(u.handle) = lower(?)";
        return ctx.db().tx(null, conn -> {
            try (PreparedStatement p = conn.prepareStatement(
                    "SELECT u.id, u.verified_at IS NOT NULL, u.banned_until IS NOT NULL AND u.banned_until > now(), "
                            + "cr.secret, u.email_enc FROM auth.users u "
                            + "JOIN auth.credentials cr ON cr.user_id = u.id AND cr.kind = 'password' "
                            + "WHERE " + where + " AND u.deleted_at IS NULL AND u.delete_requested_at IS NULL")) {
                if (byEmail) {
                    p.setBytes(1, ctx.crypto().search().hash(AuthModule.EMAIL_CONTEXT, login.toLowerCase(Locale.ROOT)));
                } else {
                    p.setString(1, login);
                }
                try (ResultSet rs = p.executeQuery()) {
                    if (!rs.next()) {
                        return null;
                    }
                    return new Found(rs.getObject(1, UUID.class), rs.getBoolean(2), rs.getBoolean(3), rs.getBytes(4),
                            rs.getBytes(5));
                }
            }
        });
    }

    private String email(Found user) {
        return new String(ctx.crypto().fields().decrypt(user.emailEnc(), "auth.users.email_enc:" + user.id()),
                StandardCharsets.UTF_8);
    }

    /** Neue Verify-Mail für einen unbestätigten User, höchstens eine pro Stunde. */
    private void resendVerify(Found user) {
        if (!verifyMails.tryAcquire(user.id().toString())) {
            return;
        }
        ctx.db().tx(null, conn -> {
            String token = Tokens.generate();
            try (PreparedStatement p = conn.prepareStatement(
                    "INSERT INTO auth.tokens (token_hash, user_id, purpose, expires_at) "
                            + "VALUES (?, ?, 'verify', now() + interval '24 hours')")) {
                p.setBytes(1, Tokens.hash(token));
                p.setObject(2, user.id());
                p.executeUpdate();
            }
            accounts.scheduleMail(MailJob.VERIFY, email(user), origin + "/verify?token=" + token);
            return null;
        });
    }

    /** Aus dem User-Agent: ohne Steuerzeichen, höchstens 100 Zeichen. */
    static String label(String userAgent) {
        if (userAgent == null) {
            return null;
        }
        String s = userAgent.replaceAll("[\\p{Cntrl}\\p{Cf}]", " ").replaceAll("\\s+", " ").strip();
        if (s.isEmpty()) {
            return null;
        }
        return s.codePointCount(0, s.length()) <= MAX_LABEL ? s : s.substring(0, s.offsetByCodePoints(0, MAX_LABEL));
    }

    // ---- /device/confirm ----

    void confirm(Context c) {
        String token = c.formParam("token");
        if (token == null || token.length() > 200 || !Tokens.wellFormed(token)) {
            throw new ApiError(400, "auth.token_invalid");
        }
        byte[] hash = Tokens.hash(token);
        dropPresentedSession(c);
        String deviceRaw = Cookies.token(c, cookies.deviceName());
        Started started;
        try {
            started = confirmTx(c, hash, deviceRaw);
        } catch (DbException e) {
            ApiError mapped = sessionError(e);
            throw mapped != null ? mapped : e;
        }
        // Das Geräte-Cookie bleibt, wie es ist (gehört schon zum Gerät). Nur die Laufzeit wird erneuert.
        cookies.set(c, cookies.deviceName(), deviceRaw, Cookies.DEVICE_MAX_AGE);
        respondStarted(c, started);
    }

    private Started confirmTx(Context c, byte[] hash, String deviceRaw) {
        return ctx.db().tx(null, conn -> {
            UUID user;
            UUID device;
            byte[] deviceHash;
            boolean banned;
            try (PreparedStatement p = conn.prepareStatement(
                    "SELECT t.user_id, t.device_id, d.token_hash, u.banned_until IS NOT NULL AND u.banned_until > now() "
                            + "FROM auth.tokens t JOIN auth.devices d ON d.id = t.device_id "
                            + "JOIN auth.users u ON u.id = t.user_id "
                            + "WHERE t.token_hash = ? AND t.purpose = 'device' AND t.used_at IS NULL "
                            + "AND t.expires_at > now() AND u.deleted_at IS NULL AND u.delete_requested_at IS NULL AND u.verified_at IS NOT NULL "
                            + "FOR UPDATE OF t")) {
                p.setBytes(1, hash);
                try (ResultSet rs = p.executeQuery()) {
                    if (!rs.next()) {
                        throw new ApiError(400, "auth.token_invalid");
                    }
                    user = rs.getObject(1, UUID.class);
                    device = rs.getObject(2, UUID.class);
                    deviceHash = rs.getBytes(3);
                    banned = rs.getBoolean(4);
                }
            }
            // Nur im selben Browser: Wer den Link aus der Mail in einem fremden Browser öffnet, bestätigt nichts.
            if (deviceRaw == null || !MessageDigest.isEqual(Tokens.hash(deviceRaw), deviceHash)) {
                throw new ApiError(400, "auth.device_mismatch");
            }
            if (banned) {
                throw new ApiError(403, "auth.banned");
            }
            try (PreparedStatement p = conn.prepareStatement(
                    "UPDATE auth.tokens SET used_at = now() WHERE token_hash = ? AND used_at IS NULL")) {
                p.setBytes(1, hash);
                if (p.executeUpdate() != 1) {
                    throw new ApiError(400, "auth.token_invalid");
                }
            }
            try (PreparedStatement p = conn.prepareStatement(
                    "UPDATE auth.devices SET confirmed_at = coalesce(confirmed_at, now()) WHERE id = ?")) {
                p.setObject(1, device);
                p.executeUpdate();
            }
            return startSession(conn, user, device);
        });
    }

    // ---- POST /logout ----

    void logout(Context c) {
        String raw = Cookies.token(c, cookies.sessionName());
        if (raw != null) {
            ctx.db().tx(null, conn -> {
                try (PreparedStatement p = conn.prepareStatement("DELETE FROM auth.sessions WHERE token_hash = ?")) {
                    p.setBytes(1, Tokens.hash(raw));
                    p.executeUpdate();
                }
                return null;
            });
        }
        cookies.clear(c, cookies.sessionName());
        c.header("Cache-Control", "no-store");
        c.status(303).header("Location", "/");
        c.result("");
    }
}
