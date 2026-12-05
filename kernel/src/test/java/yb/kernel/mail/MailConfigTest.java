package yb.kernel.mail;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import yb.kernel.Kernel;
import yb.kernel.config.ConfigException;
import yb.kernel.config.ConfigLoader;
import yb.kernel.config.TenantConfig;
import yb.kernel.crypto.Crypto;
import yb.kernel.module.ModuleContext;
import yb.kernel.module.ModuleException;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Base64;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Zusätzliche Prüfungen: Steuerzeichen, Adress-Whitelist, tenant.json und Startreihenfolge. */
class MailConfigTest {

    private static final Path VALID = Path.of("src/test/resources/config/valid.json");

    @TempDir
    Path tmp;

    @Test
    void controlCharsInSubjectAreRejected() {
        for (String c : new String[] {"\u0000", "\u000B", "\u000C", "\u007F", "\u0085", "\u009F", " ", " "}) {
            assertThrows(IllegalArgumentException.class, () -> new MailMessage("a@b.de", "Hallo" + c + "Welt", "x"));
        }
    }

    @Test
    void tabInSubjectIsAllowed() {
        new MailMessage("a@b.de", "Hallo\tWelt", "x");
    }

    @Test
    void controlCharsInToAreRejected() {
        for (String c : new String[] {"\u0000", "\u000B", "\u000C", "\u007F", "\t", " ", " "}) {
            assertThrows(IllegalArgumentException.class, () -> new MailMessage("a" + c + "@b.de", "s", "x"));
            assertThrows(IllegalArgumentException.class, () -> new MailMessage("a@b" + c + ".de", "s", "x"));
        }
    }

    @Test
    void separatorsAndSpecialsInAddressAreRejected() {
        for (String bad : new String[] {"a@b.de,c@d.de", "a@b.de;c@d.de", "<a@b.de>", "A <a@b.de>", "\"a\"@b.de",
                "(x)a@b.de", "a\\b@b.de", "[a]@b.de", "a:b@b.de", "a@b.de>", "a@.de", "a@b.", "a@b..de", "@b.de", "a@"}) {
            IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                    () -> new MailMessage(bad, "s", "x"), bad);
            assertFalse(e.getMessage().contains(bad), "Meldung gibt den Wert wieder: " + bad);
        }
    }

    @Test
    void ordinaryAddressesAreAccepted() {
        for (String ok : new String[] {"noreply@localhost", "anna.mueller+tag@example.com", "a_b%c-d@sub.example.de"}) {
            new MailMessage(ok, "s", "x");
        }
    }

    @Test
    void fromConfigRejectsBadFrom() {
        for (String from : new String[] {"", "a@b.de\nBcc: x@y.de", "kein-at", "a@b.de,c@d.de"}) {
            ConfigException e = assertThrows(ConfigException.class,
                    () -> Mails.fromConfig("dev", new TenantConfig.Mail("log", from)));
            assertTrue(e.getMessage().contains("mail.from"), e.getMessage());
        }
        assertThrows(ConfigException.class, () -> Mails.fromConfig("dev", new TenantConfig.Mail("log", null)));
    }

    @Test
    void loaderRejectsBadFrom() throws IOException {
        for (String from : new String[] {"\"\"", "\"a@b.de\\nBcc: x@y.de\"", "null", "\"a@b.de,c@d.de\""}) {
            ConfigException e = assertThrows(ConfigException.class,
                    () -> ConfigLoader.load(withMail("{ \"type\": \"log\", \"from\": " + from + " }")));
            assertTrue(e.getMessage().contains("mail.from"), e.getMessage());
        }
    }

    @Test
    void loaderRejectsMissingFrom() throws IOException {
        ConfigException e = assertThrows(ConfigException.class, () -> ConfigLoader.load(withMail("{ \"type\": \"log\" }")));
        assertTrue(e.getMessage().contains("mail.from"), e.getMessage());
    }

    @Test
    void loaderRejectsBlankType() throws IOException {
        ConfigException e = assertThrows(ConfigException.class,
                () -> ConfigLoader.load(withMail("{ \"type\": \"  \", \"from\": \"noreply@localhost\" }")));
        assertTrue(e.getMessage().contains("mail.type"), e.getMessage());
    }

    @Test
    void loaderRejectsUnknownFieldInMail() throws IOException {
        assertThrows(ConfigException.class, () -> ConfigLoader.load(
                withMail("{ \"type\": \"log\", \"from\": \"noreply@localhost\", \"host\": \"x\" }")));
    }

    @Test
    void loaderAcceptsValidMail() throws IOException {
        TenantConfig cfg = ConfigLoader.load(withMail("{ \"type\": \"log\", \"from\": \"noreply@localhost\" }"));
        assertEquals(new TenantConfig.Mail("log", "noreply@localhost"), cfg.mail());
    }

    @Test
    void configWithoutMailHasNone() {
        assertNull(ConfigLoader.load(VALID).mail());
    }

    @Test
    void ctxMailWithoutMailThrows() {
        ModuleContext ctx = new ModuleContext("demo", null, null, null, null, null, null,
                new yb.kernel.ws.WebSockets(new TenantConfig.Ws(10, 2, 1024, 20, 60), List.of(), null),
                null, new yb.kernel.settings.Settings(null), null);
        assertThrows(ModuleException.class, ctx::mail);
    }

    @Test
    void nonDevSlugWithLogMailFailsBeforeTouchingTheDb() throws IOException {
        TenantConfig base = ConfigLoader.load(VALID);
        TenantConfig cfg = new TenantConfig("prod", base.name(), base.http(),
                new TenantConfig.Db("jdbc:postgresql://127.0.0.1:1/none", 1, 1000), base.jobs(), base.ws(),
                base.texts(), List.of(), Map.of(), new TenantConfig.Mail("log", "noreply@localhost"), null);
        Crypto crypto = Crypto.fromEnv(Map.of(
                Crypto.ENV_KEYS, "1:" + Base64.getEncoder().encodeToString(new byte[32]),
                Crypto.ENV_ACTIVE, "1",
                Crypto.ENV_SEARCH_KEY, Base64.getEncoder().encodeToString("s".repeat(32).getBytes())));
        var secrets = ConfigLoader.dbSecrets(Map.of(
                ConfigLoader.ENV_MIGRATOR_PASSWORD, "m", ConfigLoader.ENV_KERNEL_PASSWORD, "k",
                ConfigLoader.ENV_MODULE_SECRET, "x".repeat(32)));
        ConfigException e = assertThrows(ConfigException.class, () -> Kernel.start(cfg, secrets, crypto, List.of()));
        assertTrue(e.getMessage().contains("mail.type") && e.getMessage().contains("prod"), e.getMessage());
    }

    /** valid.json mit zusätzlichem mail-Block. */
    private Path withMail(String mailJson) throws IOException {
        String json = Files.readString(VALID).replace("\"modules\"", "\"mail\": " + mailJson + ",\n  \"modules\"");
        Path f = tmp.resolve("tenant-" + System.nanoTime() + ".json");
        Files.writeString(f, json);
        return f;
    }
}
