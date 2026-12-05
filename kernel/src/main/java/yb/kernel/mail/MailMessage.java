package yb.kernel.mail;

/**
 * Eine Textmail. Die Prüfung im Konstruktor schützt vor Header-Injection: Zeilenumbrüche in
 * {@code to} und {@code subject} sind verboten. Die Fehlermeldungen geben den Wert nie wieder aus.
 */
public record MailMessage(String to, String subject, String textBody) {

    public MailMessage {
        if (!plausibleAddress(to)) {
            throw new IllegalArgumentException("Empfänger ist keine gültige Adresse (genau ein @, kein Zeilenumbruch)");
        }
        if (subject == null) {
            throw new IllegalArgumentException("Betreff fehlt");
        }
        if (hasLineBreak(subject)) {
            throw new IllegalArgumentException("Betreff darf keinen Zeilenumbruch enthalten");
        }
        if (textBody == null) {
            throw new IllegalArgumentException("Text fehlt");
        }
    }

    /** Grobe Prüfung: nicht null, genau ein @ mit nicht leeren Teilen, kein Zeilenumbruch, keine Leerzeichen. */
    public static boolean plausibleAddress(String address) {
        if (address == null || hasLineBreak(address) || address.chars().anyMatch(Character::isWhitespace)) {
            return false;
        }
        int at = address.indexOf('@');
        return at > 0 && at == address.lastIndexOf('@') && at < address.length() - 1;
    }

    private static boolean hasLineBreak(String s) {
        return s.chars().anyMatch(c -> c == '\r' || c == '\n' || c == ' ' || c == ' ' || c == '\u0085');
    }
}
