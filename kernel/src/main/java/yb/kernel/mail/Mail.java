package yb.kernel.mail;

/** Versand von Textmails. Welche Implementierung läuft, steht in {@code mail.type} der tenant.json. */
public interface Mail {

    /** Verschickt die Mail. Die Nachricht ist beim Erzeugen schon geprüft. */
    void send(MailMessage m);
}
