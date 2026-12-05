package yb.kernel.mail;

import yb.kernel.config.MailAddress;

/**
 * Eine Textmail. Die Prüfung im Konstruktor schützt vor Header-Injection: Steuerzeichen und Zeilenumbrüche in
 * {@code to} und {@code subject} sind verboten (Tab im Betreff ist erlaubt). Die Fehlermeldungen geben den Wert nie wieder aus.
 */
public record MailMessage(String to, String subject, String textBody) {

    public MailMessage {
        if (!plausibleAddress(to)) {
            throw new IllegalArgumentException("Empfänger ist keine gültige Adresse (genau ein @, nur erlaubte Zeichen)");
        }
        if (subject == null) {
            throw new IllegalArgumentException("Betreff fehlt");
        }
        if (hasForbiddenChar(subject)) {
            throw new IllegalArgumentException("Betreff darf keinen Steuerzeichen oder Zeilenumbruch enthalten");
        }
        if (textBody == null) {
            throw new IllegalArgumentException("Text fehlt");
        }
    }

    /** Grobe Prüfung, siehe {@link MailAddress}. */
    public static boolean plausibleAddress(String address) {
        return MailAddress.isPlausible(address);
    }

    /** Alle ISO-Steuerzeichen (CR, LF, NUL, VT, FF, DEL, C1 mit U+0085) außer Tab sowie U+2028 und U+2029. */
    private static boolean hasForbiddenChar(String s) {
        return s.chars().anyMatch(c -> (Character.isISOControl(c) && c != '\t') || c == '\u2028' || c == '\u2029');
    }
}
