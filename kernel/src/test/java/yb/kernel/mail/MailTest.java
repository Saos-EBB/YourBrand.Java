package yb.kernel.mail;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import yb.kernel.config.ConfigException;
import yb.kernel.config.TenantConfig;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.assertFalse;

/** Mail-Port: Validierung der Nachricht, LogMail und Auswahl per Config. Reiner Unit-Test ohne DB. */
class MailTest {

    private static final String LOGGER = "yb.mail.dev";

    private Logger logger;
    private ListAppender<ILoggingEvent> log;
    private Level levelBefore;

    /** logback-test.xml steht auf WARN. Hier muss auch INFO ankommen, sonst sieht der Test die Mail nicht. */
    @BeforeEach
    void captureLog() {
        logger = (Logger) LoggerFactory.getLogger(LOGGER);
        levelBefore = logger.getLevel();
        logger.setLevel(Level.INFO);
        log = new ListAppender<>();
        log.start();
        logger.addAppender(log);
    }

    @AfterEach
    void releaseLog() {
        logger.detachAppender(log);
        logger.setLevel(levelBefore);
    }

    // --- MailMessage: Subject ---

    @Test
    void validMessageIsAccepted() {
        MailMessage m = new MailMessage("user@example.com", "Hallo", "Text\nmit Zeilen\r\nerlaubt");
        assertEquals("user@example.com", m.to());
        assertEquals("Hallo", m.subject());
        assertEquals("Text\nmit Zeilen\r\nerlaubt", m.textBody());
    }

    @Test
    void lineBreakInSubjectFails() {
        for (String sep : new String[] {"\n", "\r\n", "\r", "\u2028", "\u2029", "\u0085"}) {
            String subject = "Hi" + sep + "Bcc: x";
            assertThrows(IllegalArgumentException.class,
                    () -> new MailMessage("a@b.de", subject, "body"),
                    "Subject mit Zeilenumbruch muss scheitern: " + escape(sep));
        }
    }

    // --- MailMessage: to ---

    @Test
    void lineBreakInToFails() {
        for (String sep : new String[] {"\n", "\r\n", "\r", "\u2028", "\u2029", "\u0085"}) {
            String to = "a@b.de" + sep + "c@d.de";
            assertThrows(IllegalArgumentException.class,
                    () -> new MailMessage(to, "Betreff", "body"),
                    "to mit Zeilenumbruch muss scheitern: " + escape(sep));
        }
    }

    @Test
    void toWithoutAtFails() {
        assertThrows(IllegalArgumentException.class, () -> new MailMessage("userexample.com", "s", "b"));
    }

    @Test
    void toWithTwoAtsFails() {
        assertThrows(IllegalArgumentException.class, () -> new MailMessage("a@b@example.com", "s", "b"));
    }

    @Test
    void toWithEmptyLocalOrDomainFails() {
        assertThrows(IllegalArgumentException.class, () -> new MailMessage("@example.com", "s", "b"));
        assertThrows(IllegalArgumentException.class, () -> new MailMessage("user@", "s", "b"));
        assertThrows(IllegalArgumentException.class, () -> new MailMessage("", "s", "b"));
    }

    @Test
    void nullFieldsFail() {
        assertThrows(IllegalArgumentException.class, () -> new MailMessage(null, "s", "b"));
        assertThrows(IllegalArgumentException.class, () -> new MailMessage("a@b.de", null, "b"));
        assertThrows(IllegalArgumentException.class, () -> new MailMessage("a@b.de", "s", null));
    }

    @Test
    void exceptionMessageDoesNotEchoInjectedSubject() {
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> new MailMessage("a@b.de", "Hi\r\nBcc: evil@x.de", "body"));
        assertNotEchoed(e, "evil@x.de");
    }

    @Test
    void exceptionMessageDoesNotEchoInjectedTo() {
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> new MailMessage("a@b.de\r\nBcc: evil@x.de", "Betreff", "body"));
        assertNotEchoed(e, "evil@x.de");
    }

    @Test
    void exceptionMessageDoesNotEchoInvalidAddress() {
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> new MailMessage("geheim@evil@x.de", "Betreff", "body"));
        assertNotEchoed(e, "geheim@evil@x.de");
    }

    // --- LogMail ---

    @Test
    void logMailWritesToSubjectAndBodyToLog() {
        Mail mail = new LogMail("noreply@localhost");
        log.list.clear(); // WARN beim Erzeugen nicht mitzählen

        mail.send(new MailMessage("anna@example.com", "Willkommen", "Hallo Anna,\nschön, dass du da bist."));

        assertEquals(1, log.list.size(), "genau eine Log-Zeile pro Mail");
        ILoggingEvent ev = log.list.getFirst();
        assertEquals(Level.INFO, ev.getLevel());
        assertEquals(LOGGER, ev.getLoggerName());
        String msg = ev.getFormattedMessage();
        assertTrue(msg.contains("anna@example.com"), msg);
        assertTrue(msg.contains("Willkommen"), msg);
        assertTrue(msg.contains("Hallo Anna,"), msg);
        assertTrue(msg.contains("schön, dass du da bist."), msg);
    }

    // --- Mails.fromConfig ---

    @Test
    void devTenantWithLogGivesLogMailAndWarns() {
        Mail mail = Mails.fromConfig("dev", new TenantConfig.Mail("log", "noreply@localhost"));

        assertInstanceOf(LogMail.class, mail);
        long warns = log.list.stream()
                .filter(e -> e.getLevel() == Level.WARN && e.getLoggerName().equals(LOGGER))
                .count();
        assertEquals(1, warns, "genau eine WARN beim Erzeugen");
    }

    @Test
    void nullConfigGivesNoMail() {
        assertNull(Mails.fromConfig("dev", null));
        assertNull(Mails.fromConfig("prod", null));
        assertTrue(log.list.isEmpty(), "ohne Config keine Log-Zeile");
    }

    @Test
    void nonDevTenantWithLogFailsStart() {
        ConfigException e = assertThrows(ConfigException.class,
                () -> Mails.fromConfig("prod", new TenantConfig.Mail("log", "noreply@localhost")));
        assertTrue(e.getMessage().contains("mail.type"), e.getMessage());
    }

    @Test
    void unknownTypeFailsStart() {
        for (String type : new String[] {"smtp", "pigeon"}) {
            ConfigException e = assertThrows(ConfigException.class,
                    () -> Mails.fromConfig("dev", new TenantConfig.Mail(type, "noreply@localhost")),
                    type);
            assertTrue(e.getMessage().contains("mail.type"), e.getMessage());
        }
    }

    private static void assertNotEchoed(IllegalArgumentException e, String secret) {
        String msg = String.valueOf(e.getMessage());
        assertFalse(msg.contains(secret), "Exception darf den Wert nicht wiedergeben: " + msg);
        assertFalse(msg.contains("\r") || msg.contains("\n"), "Exception-Text ohne Zeilenumbruch: " + msg);
    }

    private static String escape(String s) {
        StringBuilder sb = new StringBuilder();
        for (char c : s.toCharArray()) sb.append(String.format("\\u%04x", (int) c));
        return sb.toString();
    }
}
