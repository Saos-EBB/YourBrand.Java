package yb.kernel.http;

import io.javalin.http.Context;

import java.net.InetAddress;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Optional;

/** Helfer für Handler von Modulen. */
public final class Http {

    static final String PRINCIPAL = "yb.principal";
    static final String MODULE = "yb.module";

    private Http() {
    }

    /** Der Principal des Requests, leer ohne Anmeldung oder ohne Resolver. */
    public static Optional<Principal> principal(Context ctx) {
        return Optional.ofNullable(ctx.attribute(PRINCIPAL));
    }

    /** Das Modul, dessen Route den Request gerade bearbeitet. Leer außerhalb von Modul-Routen. */
    public static Optional<String> module(Context ctx) {
        return Optional.ofNullable(ctx.attribute(MODULE));
    }

    /** Der Principal des Requests, sonst {@code ApiError(401, "http.unauthorized")}. */
    public static Principal requirePrincipal(Context ctx) {
        return principal(ctx).orElseThrow(() -> new ApiError(401, "http.unauthorized"));
    }

    /**
     * Die IP des Clients als normalisierter Text (IPv4 dotted, IPv6 in Javas Form von {@code getHostAddress}: acht Gruppen, ohne führende Nullen, nicht komprimiert, z. B. {@code 2001:db8:0:0:0:0:0:1}; IPv4-mapped als IPv4). Nie {@code ctx.ip()} benutzen.
     * <p>
     * {@code X-Forwarded-For} zählt nur, wenn die direkte Gegenstelle ein {@code http.trustedProxies}-Eintrag ist.
     * Dann läuft der Header (mehrere Header-Zeilen zusammengefasst) von rechts nach links, und der erste Eintrag,
     * der kein vertrauenswürdiger Proxy ist, gewinnt. Sind alle vertrauenswürdig, gilt der linkeste. Ein kaputter
     * Eintrag (kein IP-Literal, leer) beendet den Lauf, es gilt der letzte vertrauenswürdige Hop (rechts davon),
     * sonst die direkte Gegenstelle. Es gibt nie DNS, nur Literale werden geparst. Ein Eintrag mit Port
     * ({@code 1.2.3.4:5678}) zählt als kaputt, der Lauf endet dort (sicher). Die Gegenstelle wird normalisiert (eine
     * Zone wie {@code %eth0} wird abgeschnitten), ist sie kein Literal, kommt ihr Text unverändert zurück.
     */
    public static String clientIp(Context ctx) {
        String remote = ctx.req().getRemoteAddr();
        int zone = remote.indexOf('%');
        InetAddress peer = TrustedProxies.parseIp(zone < 0 ? remote : remote.substring(0, zone));
        Object attr = ctx.req().getAttribute(BodyLimitFilter.PROXIES);
        TrustedProxies proxies = attr instanceof TrustedProxies t ? t : TrustedProxies.NONE;
        if (peer == null) {
            return remote;
        }
        InetAddress result = peer;
        if (proxies.contains(peer)) {
            List<String> parts = new ArrayList<>();
            for (String h : Collections.list(ctx.req().getHeaders("X-Forwarded-For"))) {
                parts.addAll(List.of(h.split(",", -1)));
            }
            for (int i = parts.size() - 1; i >= 0; i--) {
                InetAddress a = TrustedProxies.parseIp(parts.get(i).strip());
                if (a == null) {
                    break;
                }
                result = a;
                if (!proxies.contains(a)) {
                    break;
                }
            }
        }
        return result.getHostAddress();
    }
}
