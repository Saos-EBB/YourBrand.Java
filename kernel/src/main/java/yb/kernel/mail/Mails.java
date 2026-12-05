package yb.kernel.mail;

import yb.kernel.config.ConfigException;
import yb.kernel.config.MailAddress;
import yb.kernel.config.TenantConfig;

/** Baut aus dem {@code mail}-Block der tenant.json die Mail-Implementierung. */
public final class Mails {

    private Mails() {
    }

    /**
     * {@code null}, wenn kein Block konfiguriert ist. {@code log} gibt es nur für den Mandanten {@code dev},
     * jeder andere Typ ist unbekannt (SMTP kommt später). Beides ist ein Startfehler.
     */
    public static Mail fromConfig(String slug, TenantConfig.Mail cfg) {
        if (cfg == null) {
            return null;
        }
        if (!MailAddress.isPlausible(cfg.from())) {
            throw new ConfigException("Feld 'mail.from' muss eine gültige Adresse sein (genau ein @, nur erlaubte Zeichen)");
        }
        if ("log".equals(cfg.type())) {
            if (!"dev".equals(slug)) {
                throw new ConfigException("Feld 'mail.type' darf 'log' nur im Mandanten dev sein, nicht in '" + slug + "'");
            }
            LogMail.LOG.warn("Mail-Typ log: Mails werden nur ins Log geschrieben, nichts wird verschickt");
            return new LogMail(cfg.from());
        }
        throw new ConfigException("Feld 'mail.type' hat den unbekannten Wert '" + cfg.type() + "' (erlaubt: log)");
    }
}
