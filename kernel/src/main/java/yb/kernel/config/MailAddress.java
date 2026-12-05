package yb.kernel.config;

import java.util.regex.Pattern;

/** Grobe Prüfung einer Mail-Adresse, geteilt von {@code ConfigLoader} und {@code MailMessage}. */
public final class MailAddress {

    /** Lokaler Teil und Domain nur aus einer Whitelist. Keine Steuerzeichen, Leerzeichen, Kommas oder Klammern. */
    private static final Pattern ADDRESS = Pattern.compile("[A-Za-z0-9._%+-]+@[A-Za-z0-9-]+(\\.[A-Za-z0-9-]+)*");

    private MailAddress() {
    }

    /** {@code true} bei genau einem {@code @}, erlaubten Zeichen und einer Domain ohne Punkt am Rand. */
    public static boolean isPlausible(String address) {
        return address != null && address.length() <= 254 && ADDRESS.matcher(address).matches();
    }
}
