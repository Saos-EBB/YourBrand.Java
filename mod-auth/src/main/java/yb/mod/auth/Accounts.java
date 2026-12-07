package yb.mod.auth;

import yb.kernel.db.DbException;
import yb.kernel.http.ApiError;
import yb.kernel.module.ModuleContext;

import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.Base64;
import java.util.Optional;
import java.util.UUID;

/** DB-Logik von Registrierung, Verify und Setup-Token. Alles mit Parametern, nie Text in SQL. */
final class Accounts {

    private final ModuleContext ctx;
    private final String lang;
    /** Höchstens eine "Du hast schon ein Konto"-Mail pro Adresse und Stunde (pro JVM, Caffeine kann bei Last verdrängen). */
    private final Limiter existsMails;

    Accounts(ModuleContext ctx, String lang, Limiter existsMails) {
        this.ctx = ctx;
        this.lang = lang;
        this.existsMails = existsMails;
    }

    /** Löscht Konten, die nach 48 h nicht bestätigt sind (Tokens und Credentials per Cascade). Grabsteine bleiben. */
    static void purgeUnverified(Connection c) throws SQLException {
        try (PreparedStatement p = c.prepareStatement(
                "DELETE FROM auth.users WHERE verified_at IS NULL AND deleted_at IS NULL AND role <> 'owner' "
                        + "AND created_at < now() - interval '48 hours'")) {
            p.executeUpdate();
        }
    }

    /** Räumt Abgelaufenes auf: Sessions, Tokens (1 Tag Nachlauf) und Geräte, die nie bestätigt wurden (7 Tage). */
    static void purgeExpired(Connection c) throws SQLException {
        for (String sql : new String[]{
                "DELETE FROM auth.sessions WHERE expires_at < now()",
                "DELETE FROM auth.tokens WHERE expires_at < now() - interval '1 day'",
                "DELETE FROM auth.devices WHERE confirmed_at IS NULL AND created_at < now() - interval '7 days'"}) {
            try (PreparedStatement p = c.prepareStatement(sql)) {
                p.executeUpdate();
            }
        }
    }

    private boolean mayMailExists(byte[] emailHash) {
        return existsMails.tryAcquire(java.util.HexFormat.of().formatHex(emailHash));
    }

    /** Gibt es keinen Owner, legt es ein Setup-Token an (1 h) und liefert den Rohtoken (zum einmaligen Loggen). */
    Optional<String> ensureSetupToken() {
        return ctx.db().tx(null, c -> {
            try (PreparedStatement p = c.prepareStatement(
                    "SELECT 1 FROM auth.users WHERE role = 'owner' AND deleted_at IS NULL");
                 ResultSet rs = p.executeQuery()) {
                if (rs.next()) {
                    return Optional.<String>empty();
                }
            }
            String token = Tokens.generate();
            try (PreparedStatement p = c.prepareStatement(
                    "INSERT INTO auth.tokens (token_hash, purpose, expires_at) VALUES (?, 'setup', now() + interval '1 hour')")) {
                p.setBytes(1, Tokens.hash(token));
                p.executeUpdate();
            }
            return Optional.of(token);
        });
    }

    boolean setupValid(byte[] hash) {
        return ctx.db().tx(null, c -> exists(c,
                "SELECT 1 FROM auth.tokens WHERE token_hash = ? AND purpose = 'setup' AND used_at IS NULL AND expires_at > now()",
                hash));
    }

    boolean handleTaken(String handle) {
        return ctx.db().tx(null, c -> exists(c, "SELECT 1 FROM auth.users WHERE lower(handle) = lower(?)", handle));
    }

    /**
     * Legt das Konto an oder (E-Mail schon vergeben) schickt dem Inhaber die Mail "Du hast schon ein Konto".
     * Beides sieht der Aufrufer gleich. Alles in einer tx: Ohne Einwilligung gibt es kein Konto.
     */
    void register(String handle, String email, byte[] passwordHash, byte[] setupHash, String origin) {
        byte[] emailHash = ctx.crypto().search().hash(AuthModule.EMAIL_CONTEXT, email);
        try {
            ctx.db().tx(null, c -> {
                if (exists(c, "SELECT 1 FROM auth.users WHERE email_hash = ?", emailHash)) {
                    if (mayMailExists(emailHash)) {
                        scheduleMail(MailJob.EXISTS, email, "");
                    }
                    return null;
                }
                if (exists(c, "SELECT 1 FROM auth.users WHERE lower(handle) = lower(?)", handle)) {
                    throw new ApiError(409, "auth.handle_taken");
                }
                String role = "user";
                if (setupHash != null) {
                    try (PreparedStatement p = c.prepareStatement(
                            "UPDATE auth.tokens SET used_at = now() WHERE token_hash = ? AND purpose = 'setup' "
                                    + "AND used_at IS NULL AND expires_at > now()")) {
                        p.setBytes(1, setupHash);
                        if (p.executeUpdate() != 1) {
                            throw new ApiError(400, "auth.setup_invalid");
                        }
                    }
                    role = "owner";
                }
                UUID id = insertUser(c, handle, email, emailHash, passwordHash, role, false);
                String token = Tokens.generate();
                try (PreparedStatement p = c.prepareStatement(
                        "INSERT INTO auth.tokens (token_hash, user_id, purpose, expires_at) "
                                + "VALUES (?, ?, 'verify', now() + interval '24 hours')")) {
                    p.setBytes(1, Tokens.hash(token));
                    p.setObject(2, id);
                    p.executeUpdate();
                }
                scheduleMail(MailJob.VERIFY, email, origin + "/verify?token=" + token);
                return null;
            });
        } catch (DbException e) {
            String violated = uniqueViolation(e);
            if (violated == null) {
                throw e;
            }
            // Paralleler Request war schneller: Rollback ist erfolgt, nichts ist halb geschrieben.
            if (violated.contains("users_one_owner")) {
                throw new ApiError(400, "auth.setup_invalid");
            }
            if (violated.contains("users_handle")) {
                throw new ApiError(409, "auth.handle_taken");
            }
            if (!violated.contains("email_hash")) {
                throw e;
            }
            // Paralleler Request mit derselben Adresse war schneller: Wie im sequentiellen Fall bekommt der Inhaber
            // die "Du hast schon ein Konto"-Mail, in einer neuen tx.
            if (mayMailExists(emailHash)) {
                ctx.db().tx(null, c -> {
                    scheduleMail(MailJob.EXISTS, email, "");
                    return null;
                });
            }
        }
    }

    /** Legt User, Passwort und Einwilligung an (gemeinsam für Registrierung und Dev-Seed). Gibt die Id zurück. */
    private UUID insertUser(Connection c, String handle, String email, byte[] emailHash, byte[] passwordHash,
                            String role, boolean verified) throws SQLException {
        UUID id;
        try (PreparedStatement p = c.prepareStatement("SELECT uuidv7()"); ResultSet rs = p.executeQuery()) {
            rs.next();
            id = rs.getObject(1, UUID.class);
        }
        byte[] emailEnc = ctx.crypto().fields().encrypt(email.getBytes(StandardCharsets.UTF_8),
                "auth.users.email_enc:" + id);
        try (PreparedStatement p = c.prepareStatement(
                "INSERT INTO auth.users (id, handle, email_enc, email_hash, role, verified_at) "
                        + "VALUES (?, ?, ?, ?, ?, CASE WHEN ? THEN now() END)")) {
            p.setObject(1, id);
            p.setString(2, handle);
            p.setBytes(3, emailEnc);
            p.setBytes(4, emailHash);
            p.setString(5, role);
            p.setBoolean(6, verified);
            p.executeUpdate();
        }
        try (PreparedStatement p = c.prepareStatement(
                "INSERT INTO auth.credentials (user_id, kind, secret) VALUES (?, 'password', ?)")) {
            p.setObject(1, id);
            p.setBytes(2, passwordHash);
            p.executeUpdate();
        }
        try (PreparedStatement p = c.prepareStatement("SELECT legal.record_consent(?, ?)")) {
            p.setObject(1, id);
            p.setArray(2, c.createArrayOf("text", new String[]{"terms", "privacy"}));
            p.execute();
        }
        return id;
    }

    /** Dev-Seed: verifiziertes Konto ohne Mail. Gibt es den Handle (ohne Groß/Klein) schon, dessen Id, sonst die neue. */
    UUID createVerified(String handle, String email, byte[] passwordHash) {
        byte[] emailHash = ctx.crypto().search().hash(AuthModule.EMAIL_CONTEXT, email.strip().toLowerCase(java.util.Locale.ROOT));
        return ctx.db().tx(null, c -> {
            Optional<UUID> existing = findByHandle(c, handle);
            return existing.isPresent() ? existing.get()
                    : insertUser(c, handle, email, emailHash, passwordHash, "user", true);
        });
    }

    Optional<UUID> findByHandle(String handle) {
        return ctx.db().tx(null, c -> findByHandle(c, handle));
    }

    private static Optional<UUID> findByHandle(Connection c, String handle) throws SQLException {
        try (PreparedStatement p = c.prepareStatement(
                "SELECT id FROM auth.users WHERE lower(handle) = lower(?) AND deleted_at IS NULL")) {
            p.setString(1, handle);
            try (ResultSet rs = p.executeQuery()) {
                return rs.next() ? Optional.of(rs.getObject(1, UUID.class)) : Optional.empty();
            }
        }
    }

    /** Verbraucht ein Verify-Token und setzt {@code verified_at}. {@code false}: unbekannt, abgelaufen oder benutzt. */
    boolean verify(byte[] hash) {
        return ctx.db().tx(null, c -> {
            UUID user;
            try (PreparedStatement p = c.prepareStatement(
                    "UPDATE auth.tokens SET used_at = now() WHERE token_hash = ? AND purpose = 'verify' "
                            + "AND used_at IS NULL AND expires_at > now() RETURNING user_id")) {
                p.setBytes(1, hash);
                try (ResultSet rs = p.executeQuery()) {
                    if (!rs.next()) {
                        return false;
                    }
                    user = rs.getObject(1, UUID.class);
                }
            }
            try (PreparedStatement p = c.prepareStatement(
                    "UPDATE auth.users SET verified_at = coalesce(verified_at, now()) WHERE id = ? AND deleted_at IS NULL")) {
                p.setObject(1, user);
                p.executeUpdate();
            }
            return true;
        });
    }

    /** Plant den Mail-Job in der laufenden tx. Adresse und Link sind verschlüsselt (AAD mit der Job-Id). */
    void scheduleMail(String kind, String to, String url) {
        String id = UUID.randomUUID().toString();
        byte[] sealed = ctx.crypto().fields().encrypt((to + "\n" + url).getBytes(StandardCharsets.UTF_8),
                "auth.mail.payload:" + id);
        ctx.jobs().schedule("auth.mail", id,
                new MailJob(id, lang, kind, Base64.getEncoder().encodeToString(sealed)), Instant.now());
    }

    private static boolean exists(Connection c, String sql, Object param) throws SQLException {
        try (PreparedStatement p = c.prepareStatement(sql)) {
            p.setObject(1, param);
            try (ResultSet rs = p.executeQuery()) {
                return rs.next();
            }
        }
    }

    /** Die SQLException-Meldung einer Unique-Verletzung (SQLState 23505) in der Cause-Kette, sonst null. */
    private static String uniqueViolation(Throwable t) {
        for (; t != null; t = t.getCause()) {
            if (t instanceof SQLException s && "23505".equals(s.getSQLState())) {
                return String.valueOf(s.getMessage());
            }
        }
        return null;
    }
}
