package yb.mod.auth;

import io.javalin.http.Context;
import io.javalin.http.HandlerType;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import yb.kernel.crypto.Crypto;
import yb.kernel.gdpr.GdprService;
import yb.kernel.http.Access;
import yb.kernel.http.ApiError;
import yb.kernel.http.Http;
import yb.kernel.http.RouteClass;
import yb.kernel.jobs.OneTimeJob;
import yb.kernel.jobs.RecurringJob;
import yb.kernel.mail.MailMessage;
import yb.kernel.module.Module;
import yb.kernel.module.ModuleContext;
import yb.kernel.module.ModuleException;
import yb.kernel.web.Web;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Base64;
import java.util.Locale;
import java.util.Set;

/**
 * Konten: Registrierung mit Einwilligung und E-Mail-Bestätigung. Login, Geräte und Sessions, Passwort-Reset, Konto-Seite, DSGVO und die Admin-Rolle.
 */
public final class AuthModule implements Module {

    private static final Logger SETUP_LOG = LoggerFactory.getLogger("yb.mod.auth.setup");

    static final String EMAIL_CONTEXT = "auth.users.email";
    static final int REGISTER_PER_HOUR = 5;
    static final int MAX_EMAIL = 254;
    static final int MIN_PASSWORD = 12;
    static final int MAX_PASSWORD = 128;

    @Override
    public String name() {
        return "auth";
    }

    @Override
    public Set<String> requires() {
        return Set.of("legal");
    }

    @Override
    public Set<String> dbUses() {
        return Set.of("legal.record_consent(uuid, text[])", "legal.current_versions()");
    }

    /** Ports für das spätere Modul security. Die Pflichten (SECURITY DEFINER, search_path, PUBLIC) prüft der Kernel. */
    @Override
    public Set<String> dbPorts() {
        return Set.of("auth.set_ban(uuid, timestamptz)", "auth.revoke_sessions(uuid)", "auth.role_of(uuid)");
    }

    @Override
    public void start(ModuleContext ctx) {
        AuthConfig cfg = AuthConfig.parse(ctx.config());
        cfg.checkTenant(ctx.tenant().slug());
        String origin = ctx.tenant().origin()
                .orElseThrow(() -> new ModuleException("Modul auth braucht mindestens einen Eintrag in http.allowedOrigins"));
        String lang = ctx.tenant().defaultLanguage();
        cfg.checkHeap(Runtime.getRuntime().maxMemory());
        // Fehlt der mail-Block, soll der Start scheitern und nicht ein Job endlos wiederholt werden.
        ctx.mail();
        if (proxyWarningNeeded(ctx.tenant().slug(), ctx.tenant().trustedProxies())) {
            LoggerFactory.getLogger(AuthModule.class).warn("http.trustedProxies ist leer: Hinter einem Reverse-Proxy sähen "
                    + "alle User dieselbe IP und teilten sich das Rate-Limit der Registrierung");
        }
        Passwords passwords = new Passwords(cfg);
        LeakCheck leak = new LeakCheck(cfg.leakCheck(), cfg.leakCheckUrl());
        Limiter registerLimit = new Limiter(REGISTER_PER_HOUR, Duration.ofHours(1));
        Accounts accounts = new Accounts(ctx, lang, new Limiter(1, Duration.ofHours(1)));
        Cookies cookies = new Cookies(!"dev".equals(ctx.tenant().slug()));
        if ("dev".equals(ctx.tenant().slug())) {
            // Nur dev: verifizierte Konten für das Modul devseed (Review-Regel: nur devseed nutzt den Port).
            ctx.provide(yb.ports.devseed.SeedAccounts.class, new AuthSeed(accounts, passwords));
        }
        Login login = new Login(ctx, accounts, passwords, cookies, origin, lang, cfg.devTrustNewDevices());
        if (cfg.devTrustNewDevices()) {
            LoggerFactory.getLogger(AuthModule.class).warn("auth.devTrustNewDevices ist an: neue Geräte gelten ohne Mail als bestätigt");
        }

        // Mails nur aus Jobs: hängt an der tx der Registrierung, ein Versandfehler blockiert nichts.
        ctx.job(new OneTimeJob<>("auth.mail", MailJob.class, (d, c) -> sendMail(ctx, d)));
        // Unbestätigte Konten verfallen nach 48 h: sonst ließe sich mit fremden Adressen Mail-Squatting betreiben.
        ctx.job(RecurringJob.every("auth.purge_unverified", Duration.ofHours(1), Accounts::purgeUnverified));
        ctx.job(RecurringJob.every("auth.purge_expired", Duration.ofHours(1), Accounts::purgeExpired));
        Reset reset = new Reset(ctx, passwords, leak, origin, lang);
        ctx.job(new OneTimeJob<>("auth.reset_request", ResetJob.class, reset::job));
        AccountRoutes account = new AccountRoutes(ctx, login, passwords, leak, cookies, ctx.port(GdprService.class));
        ctx.gdpr(new AuthGdpr(ctx.crypto()));
        ctx.principalResolver(new SessionResolver(ctx, cookies));
        ctx.nav("auth.nav.login", "/login", Access.GUEST, 900);
        ctx.nav("auth.nav.register", "/register", Access.GUEST, 910);
        ctx.nav("auth.nav.account", "/account", Access.USER, 915);
        ctx.nav("auth.nav.logout", "/logout", Access.USER, 920);

        ctx.route(HandlerType.GET, "/reset", RouteClass.NORMAL, Access.PUBLIC, c -> Web.render(c, "auth/reset.jte", null));
        ctx.route(HandlerType.POST, "/reset", RouteClass.NORMAL, Access.PUBLIC, reset::request);
        ctx.route(HandlerType.GET, "/reset/confirm", RouteClass.LIGHT, Access.PUBLIC, reset::form);
        ctx.route(HandlerType.POST, "/reset/confirm", RouteClass.NORMAL, Access.PUBLIC, reset::confirm);
        ctx.route(HandlerType.GET, "/account", RouteClass.NORMAL, Access.USER, account::page);
        ctx.route(HandlerType.POST, "/account/devices/{id}/logout", RouteClass.NORMAL, Access.USER, account::deviceLogout);
        ctx.route(HandlerType.POST, "/account/password", RouteClass.NORMAL, Access.USER, account::changePassword);
        ctx.route(HandlerType.GET, "/account/export", RouteClass.HEAVY, Access.USER, account::export);
        ctx.route(HandlerType.POST, "/account/delete", RouteClass.NORMAL, Access.USER, account::delete);
        ctx.route(HandlerType.POST, "/account/admin", RouteClass.NORMAL, Access.role("owner"), account::admin);

        ctx.route(HandlerType.GET, "/login", RouteClass.NORMAL, Access.PUBLIC, c -> Web.render(c, "auth/login.jte", null));
        ctx.route(HandlerType.POST, "/login", RouteClass.NORMAL, Access.PUBLIC, login::login);
        ctx.route(HandlerType.GET, "/device/confirm", RouteClass.LIGHT, Access.PUBLIC, c -> {
            // Keine Zustandsänderung per GET: Mail-Scanner rufen Links auf. Erst das POST bestätigt.
            String token = c.queryParam("token");
            Web.render(c, "auth/deviceconfirm.jte", new AuthViews.DeviceConfirm(token == null ? "" : token));
            c.header("Cache-Control", "no-store");
        });
        ctx.route(HandlerType.POST, "/device/confirm", RouteClass.NORMAL, Access.PUBLIC, login::confirm);
        ctx.route(HandlerType.GET, "/logout", RouteClass.LIGHT, Access.PUBLIC, c -> Web.render(c, "auth/logout.jte", null));
        ctx.route(HandlerType.POST, "/logout", RouteClass.NORMAL, Access.PUBLIC, login::logout);

        ctx.route(HandlerType.GET, "/register", RouteClass.NORMAL, Access.PUBLIC, c -> {
            String setup = c.queryParam("setup");
            Web.render(c, "auth/register.jte", new AuthViews.Register(setup == null || setup.isBlank() ? null : setup));
        });
        ctx.route(HandlerType.POST, "/register", RouteClass.NORMAL, Access.PUBLIC, c -> {
            register(c, accounts, passwords, leak, registerLimit, origin, ctx.crypto());
            Web.render(c, "auth/message.jte", new AuthViews.Message("auth.register.title", "auth.register.sent"));
        });
        ctx.route(HandlerType.GET, "/verify", RouteClass.LIGHT, Access.PUBLIC, c -> {
            // Keine Zustandsänderung per GET: Mail-Scanner rufen Links auf. Erst das POST bestätigt.
            String token = c.queryParam("token");
            Web.render(c, "auth/verify.jte", new AuthViews.Verify(token == null ? "" : token));
            // Die URL trägt das Token: nie zwischenspeichern.
            c.header("Cache-Control", "no-store");
        });
        ctx.route(HandlerType.POST, "/verify", RouteClass.NORMAL, Access.PUBLIC, c -> {
            String token = c.formParam("token");
            if (token == null || token.isEmpty() || token.length() > 200 || !accounts.verify(Tokens.hash(token))) {
                throw new ApiError(400, "auth.token_invalid");
            }
            Web.render(c, "auth/message.jte", new AuthViews.Message("auth.verify.title", "auth.verify.done"));
        });

        accounts.ensureSetupToken().ifPresent(token ->
                SETUP_LOG.warn("Kein Owner vorhanden. Owner registrieren (1 h gültig): {}/register?setup={}", origin, token));
    }

    private void register(Context c, Accounts accounts, Passwords passwords, LeakCheck leak, Limiter limiter,
                          String origin, Crypto crypto) {
        if (!limiter.tryAcquire(Limiter.ipKey(Http.clientIp(c)))) {
            throw new ApiError(429, "auth.rate_limited");
        }
        if (!"on".equals(c.formParam("consent"))) {
            throw new ApiError(400, "auth.consent_required");
        }
        String handle = c.formParam("handle");
        if (!Handles.valid(handle)) {
            throw new ApiError(400, "auth.handle_invalid");
        }
        String rawEmail = c.formParam("email");
        String email = rawEmail == null ? "" : rawEmail.strip().toLowerCase(Locale.ROOT);
        if (email.length() > MAX_EMAIL || !MailMessage.plausibleAddress(email)) {
            throw new ApiError(400, "auth.email_invalid");
        }
        String password = c.formParam("password");
        if (password == null) {
            throw new ApiError(400, "auth.password_invalid");
        }
        int len = password.codePointCount(0, password.length());
        if (len < MIN_PASSWORD || len > MAX_PASSWORD) {
            throw new ApiError(400, "auth.password_invalid");
        }
        String setupParam = c.formParam("setup");
        String setup = setupParam == null || setupParam.isBlank() ? null : setupParam;
        if (setup != null && !accounts.setupValid(Tokens.hash(setup))) {
            throw new ApiError(400, "auth.setup_invalid");
        }
        if (leak.isPwned(password)) {
            throw new ApiError(400, "auth.password_pwned");
        }
        if (accounts.handleTaken(handle)) {
            throw new ApiError(409, "auth.handle_taken");
        }
        // Immer hashen, bevor entschieden wird, ob die E-Mail neu ist: Beide Pfade kosten dieselbe Argon2-Zeit,
        // sonst ließe sich über die Antwortzeit erkennen, ob eine Adresse registriert ist.
        byte[] hash = passwords.hash(password);
        accounts.register(handle, email, hash, setup == null ? null : Tokens.hash(setup), origin);
    }

    /** Länge (Code Points) und Leak-Check des neuen Passworts, wie bei der Registrierung. Gibt das Passwort zurück. */
    static String checkNewPassword(String password, LeakCheck leak) {
        if (password == null) {
            throw new ApiError(400, "auth.password_invalid");
        }
        int len = password.codePointCount(0, password.length());
        if (len < MIN_PASSWORD || len > MAX_PASSWORD) {
            throw new ApiError(400, "auth.password_invalid");
        }
        if (leak.isPwned(password)) {
            throw new ApiError(400, "auth.password_pwned");
        }
        return password;
    }

    private static void sendMail(ModuleContext ctx, MailJob d) {
        byte[] plain = ctx.crypto().fields().decrypt(Base64.getDecoder().decode(d.payload()),
                "auth.mail.payload:" + d.id());
        String[] parts = new String(plain, StandardCharsets.UTF_8).split("\n", 2);
        String to = parts[0];
        String url = parts.length > 1 ? parts[1] : "";
        MailMessage m = switch (d.kind()) {
            case MailJob.VERIFY -> new MailMessage(to, ctx.texts().get(d.lang(), "auth.mail.verify.subject"),
                    ctx.texts().get(d.lang(), "auth.mail.verify.body", url));
            case MailJob.DEVICE -> new MailMessage(to, ctx.texts().get(d.lang(), "auth.mail.device.subject"),
                    ctx.texts().get(d.lang(), "auth.mail.device.body", url));
            case MailJob.EXISTS -> new MailMessage(to, ctx.texts().get(d.lang(), "auth.mail.exists.subject"),
                    ctx.texts().get(d.lang(), "auth.mail.exists.body"));
            default -> throw new IllegalStateException("unbekannte Mail-Art " + d.kind());
        };
        ctx.mail().send(m);
    }

    /** Ohne trustedProxies sieht der Kernel nur die Proxy-IP: alle User teilten sich ein Limit (außer im Mandanten dev). */
    static boolean proxyWarningNeeded(String slug, java.util.List<String> trustedProxies) {
        return trustedProxies.isEmpty() && !"dev".equals(slug);
    }
}
