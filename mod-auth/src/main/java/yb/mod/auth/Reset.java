package yb.mod.auth;

import io.javalin.http.Context;
import org.slf4j.LoggerFactory;
import yb.kernel.crypto.CryptoException;
import yb.kernel.http.ApiError;
import yb.kernel.http.Http;
import yb.kernel.mail.MailMessage;
import yb.kernel.module.ModuleContext;
import yb.kernel.web.Web;

import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.HexFormat;
import java.util.Locale;
import java.util.UUID;

/**
 * Passwort-Reset. Der Request plant nur einen Job mit der verschlüsselten Adresse und antwortet immer gleich: Er
 * schlägt nichts nach und ist darum für bekannte und unbekannte Adressen gleich schnell. Erst der Job sucht den User,
 * legt das Token an und schickt die Mail.
 */
final class Reset {

    static final int REQUESTS_PER_HOUR = 5;

    private final ModuleContext ctx;
    private final Passwords passwords;
    private final LeakCheck leak;
    private final String origin;
    private final String lang;
    private final Limiter requestLimit = new Limiter(REQUESTS_PER_HOUR, Duration.ofHours(1));
    /** Schutz vor Verstärkung: Jeder gültig aussehende Confirm-Request kostet sonst Leak-Check und Argon2. */
    private final Limiter confirmLimit = new Limiter(10, Duration.ofMinutes(10));
    /** Höchstens eine Reset-Mail pro Adresse und Stunde (pro JVM), still. */
    private final Limiter mails = new Limiter(1, Duration.ofHours(1));

    Reset(ModuleContext ctx, Passwords passwords, LeakCheck leak, String origin, String lang) {
        this.ctx = ctx;
        this.passwords = passwords;
        this.leak = leak;
        this.origin = origin;
        this.lang = lang;
    }

    // ---- POST /reset ----

    void request(Context c) {
        if (!requestLimit.tryAcquire(Limiter.ipKey(Http.clientIp(c)))) {
            throw new ApiError(429, "auth.rate_limited");
        }
        String raw = c.formParam("email");
        String email = raw == null ? "" : raw.strip().toLowerCase(Locale.ROOT);
        // Eine ungültige Adresse bekommt dieselbe Antwort, es gibt nur keinen Job.
        if (email.length() <= AuthModule.MAX_EMAIL && MailMessage.plausibleAddress(email)) {
            String id = UUID.randomUUID().toString();
            byte[] sealed = ctx.crypto().fields().encrypt(email.getBytes(StandardCharsets.UTF_8), "auth.reset.payload:" + id);
            ResetJob job = new ResetJob(id, lang, Base64.getEncoder().encodeToString(sealed));
            ctx.db().tx(null, conn -> {
                ctx.jobs().schedule("auth.reset_request", id, job, Instant.now());
                return null;
            });
        }
        Web.render(c, "auth/message.jte", new AuthViews.Message("auth.reset.title", "auth.reset.sent", "auth-reset-sent"));
    }

    /** Der Job: User suchen, Token anlegen, Mail senden. Alles in der tx des Jobs, ein Versandfehler rollt das Token zurück. */
    void job(ResetJob d, Connection conn) throws SQLException {
        String email;
        try {
            email = new String(ctx.crypto().fields().decrypt(Base64.getDecoder().decode(d.payload()),
                    "auth.reset.payload:" + d.id()), StandardCharsets.UTF_8);
        } catch (CryptoException | IllegalArgumentException | NullPointerException e) {
            // Nie lesbar: Wiederholen würde nichts ändern (Giftjob). Nur die Klasse loggen, nie Inhalt oder Message.
            LoggerFactory.getLogger(Reset.class).warn("auth.reset_request {} verworfen: Payload nicht lesbar ({})", d.id(),
                    e.getClass().getSimpleName());
            return;
        }
        byte[] emailHash = ctx.crypto().search().hash(AuthModule.EMAIL_CONTEXT, email);
        UUID user;
        try (PreparedStatement p = conn.prepareStatement(
                "SELECT id FROM auth.users WHERE email_hash = ? AND deleted_at IS NULL AND delete_requested_at IS NULL")) {
            p.setBytes(1, emailHash);
            try (ResultSet rs = p.executeQuery()) {
                if (!rs.next()) {
                    return;
                }
                user = rs.getObject(1, UUID.class);
            }
        }
        String key = HexFormat.of().formatHex(emailHash);
        if (!mails.tryAcquire(key)) {
            return;
        }
        boolean sent = false;
        try {
            String token = Tokens.generate();
            try (PreparedStatement p = conn.prepareStatement(
                    "INSERT INTO auth.tokens (token_hash, user_id, purpose, expires_at) "
                            + "VALUES (?, ?, 'reset', now() + interval '30 minutes')")) {
                p.setBytes(1, Tokens.hash(token));
                p.setObject(2, user);
                p.executeUpdate();
            }
            ctx.mail().send(new MailMessage(email, ctx.texts().get(d.lang(), "auth.mail.reset.subject"),
                    ctx.texts().get(d.lang(), "auth.mail.reset.body", origin + "/reset/confirm?token=" + token)));
            sent = true;
        } finally {
            // Jeder Fehler nach dem Reservieren (der Job wird wiederholt): der Versuch zählt nicht als Mail dieser Stunde.
            if (!sent) {
                mails.release(key);
            }
        }
    }

    // ---- GET/POST /reset/confirm ----

    void form(Context c) {
        String token = c.queryParam("token");
        Web.render(c, "auth/resetconfirm.jte", new AuthViews.ResetConfirm(token == null ? "" : token));
        // Die URL trägt das Token: nie zwischenspeichern.
        c.header("Cache-Control", "no-store");
    }

    void confirm(Context c) {
        if (!confirmLimit.tryAcquire(Limiter.ipKey(Http.clientIp(c)))) {
            throw new ApiError(429, "auth.rate_limited");
        }
        String token = c.formParam("token");
        if (token == null || token.length() > 200 || !Tokens.wellFormed(token)) {
            throw new ApiError(400, "auth.token_invalid");
        }
        byte[] tokenHash = Tokens.hash(token);
        // Billige Vorprüfung vor Leak-Check und Argon2: Ein erfundenes Token darf nichts Teures auslösen.
        // Maßgeblich bleibt das atomare UPDATE ... RETURNING unten.
        boolean open = ctx.db().tx(null, conn -> {
            try (PreparedStatement p = conn.prepareStatement(
                    "SELECT 1 FROM auth.tokens t JOIN auth.users u ON u.id = t.user_id WHERE t.token_hash = ? "
                            + "AND t.purpose = 'reset' AND t.used_at IS NULL AND t.expires_at > now() "
                            + "AND u.deleted_at IS NULL AND u.delete_requested_at IS NULL")) {
                p.setBytes(1, tokenHash);
                try (ResultSet rs = p.executeQuery()) {
                    return rs.next();
                }
            }
        });
        if (!open) {
            throw new ApiError(400, "auth.token_invalid");
        }
        // Das Token wird erst verbraucht, wenn das Passwort gilt: Ein zu kurzes Passwort kostet den Link nicht.
        // Ohne gültiges Token bekommt niemand etwas über die Passwortregeln heraus, das nicht schon öffentlich wäre.
        String password = AuthModule.checkNewPassword(c.formParam("password"), leak);
        byte[] hash = passwords.hash(password);
        ctx.db().tx(null, conn -> {
            UUID user;
            try (PreparedStatement p = conn.prepareStatement(
                    "UPDATE auth.tokens SET used_at = now() WHERE token_hash = ? AND purpose = 'reset' "
                            + "AND used_at IS NULL AND expires_at > now() RETURNING user_id")) {
                p.setBytes(1, tokenHash);
                try (ResultSet rs = p.executeQuery()) {
                    if (!rs.next()) {
                        throw new ApiError(400, "auth.token_invalid");
                    }
                    user = rs.getObject(1, UUID.class);
                }
            }
            // Der Link beweist die Adresse. Ein gelöschtes Konto hat keine Zeile mehr: dann gilt das Token als ungültig.
            try (PreparedStatement p = conn.prepareStatement(
                    "UPDATE auth.users SET verified_at = coalesce(verified_at, now()) "
                            + "WHERE id = ? AND deleted_at IS NULL AND delete_requested_at IS NULL")) {
                p.setObject(1, user);
                if (p.executeUpdate() != 1) {
                    throw new ApiError(400, "auth.token_invalid");
                }
            }
            try (PreparedStatement p = conn.prepareStatement(
                    "UPDATE auth.credentials SET secret = ? WHERE user_id = ? AND kind = 'password'")) {
                p.setBytes(1, hash);
                p.setObject(2, user);
                if (p.executeUpdate() != 1) {
                    throw new ApiError(400, "auth.token_invalid");
                }
            }
            try (PreparedStatement p = conn.prepareStatement("DELETE FROM auth.sessions WHERE user_id = ?")) {
                p.setObject(1, user);
                p.executeUpdate();
            }
            // Alle offenen Tokens (jede Art: Verify, Device, weitere Resets) sind danach tot.
            try (PreparedStatement p = conn.prepareStatement(
                    "UPDATE auth.tokens SET used_at = now() WHERE user_id = ? AND used_at IS NULL")) {
                p.setObject(1, user);
                p.executeUpdate();
            }
            // Wer das Passwort vergessen hat, kann nicht ausschließen, dass jemand anderes ein Gerät bestätigt hat:
            // Alle Geräte werden vergessen und müssen beim nächsten Login per Mail neu bestätigt werden.
            try (PreparedStatement p = conn.prepareStatement("DELETE FROM auth.devices WHERE user_id = ?")) {
                p.setObject(1, user);
                p.executeUpdate();
            }
            return null;
        });
        Web.render(c, "auth/message.jte", new AuthViews.Message("auth.resetconfirm.title", "auth.reset.done", "auth-reset-done"));
        c.header("Cache-Control", "no-store");
    }
}
