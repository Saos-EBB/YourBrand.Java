package yb.mod.auth;

import io.javalin.http.Context;

/** Die beiden Cookies von auth. Flags und Laufzeiten sind fest, nur {@code Secure} hängt vom Mandanten ab. */
final class Cookies {

    private static final String SESSION = "yb_session";
    private static final String DEVICE = "yb_device";
    /** 30 Tage (Verlängerung bei Nutzung, höchstens bis 90 Tage nach Anlage). */
    static final int SESSION_MAX_AGE = 2_592_000;
    /** 400 Tage: die Obergrenze, die Browser für Max-Age erlauben. */
    static final int DEVICE_MAX_AGE = 34_560_000;

    private final boolean secure;

    Cookies(boolean secure) {
        this.secure = secure;
    }

    /**
     * Außerhalb von dev mit Präfix {@code __Host-}: Der Browser nimmt solche Cookies nur mit Secure, Path=/ und ohne
     * Domain an. Eine Subdomain kann so kein Cookie gleichen Namens setzen (Cookie Tossing).
     */
    String sessionName() {
        return secure ? "__Host-" + SESSION : SESSION;
    }

    String deviceName() {
        return secure ? "__Host-" + DEVICE : DEVICE;
    }

    /** Setzt das Cookie. {@code value} ist ein Token (Base64url), nie Nutzereingabe. */
    void set(Context c, String name, String value, int maxAge) {
        c.res().addHeader("Set-Cookie", header(name, value, maxAge));
    }

    String header(String name, String value, int maxAge) {
        return name + "=" + value + "; Max-Age=" + maxAge + "; Path=/; HttpOnly; SameSite=Lax" + (secure ? "; Secure" : "");
    }

    void clear(Context c, String name) {
        set(c, name, "", 0);
    }

    /** Der Rohwert des Cookies, wenn er die Form eines Tokens hat, sonst null. */
    static String token(Context c, String name) {
        String v = c.cookie(name);
        return Tokens.wellFormed(v) ? v : null;
    }
}
