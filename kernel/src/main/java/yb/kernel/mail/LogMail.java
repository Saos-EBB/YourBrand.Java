package yb.kernel.mail;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Dev-Mail: schreibt die Mail ins Log, verschickt nichts. */
public final class LogMail implements Mail {

    static final Logger LOG = LoggerFactory.getLogger("yb.mail.dev");

    private final String from;

    public LogMail(String from) {
        this.from = from;
    }

    @Override
    public void send(MailMessage m) {
        LOG.info("Mail von {} an {}, Betreff: {}\n{}", from, m.to(), m.subject(), m.textBody());
    }
}
