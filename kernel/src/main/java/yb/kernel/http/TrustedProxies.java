package yb.kernel.http;

import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

/**
 * Die vertrauenswürdigen Proxys aus {@code http.trustedProxies} (IPs und CIDRs, IPv4 und IPv6).
 * Adressen werden nur als Literale geparst, nie über DNS ({@code InetAddress.getByName} wird nirgends benutzt).
 */
public final class TrustedProxies {

    private static final Pattern V4 = Pattern.compile("^(0|[1-9][0-9]{0,2})(\\.(0|[1-9][0-9]{0,2})){3}$");
    private static final Pattern HEX = Pattern.compile("^[0-9A-Fa-f]{1,4}$");
    private static final Pattern PREFIX = Pattern.compile("^(0|[1-9][0-9]{0,2})$");

    public static final TrustedProxies NONE = new TrustedProxies(List.of());

    private record Net(byte[] addr, int prefix) {
    }

    private final List<Net> nets;

    private TrustedProxies(List<Net> nets) {
        this.nets = nets;
    }

    /** @throws IllegalArgumentException mit dem Index des ersten ungültigen Eintrags, ohne den Eintrag selbst */
    public static TrustedProxies parse(List<String> entries) {
        List<Net> nets = new ArrayList<>();
        for (int i = 0; i < entries.size(); i++) {
            Net n = parseNet(entries.get(i));
            if (n == null) {
                throw new IllegalArgumentException("Eintrag " + i + " ist keine IP-Adresse oder CIDR");
            }
            nets.add(n);
        }
        return new TrustedProxies(List.copyOf(nets));
    }

    private static Net parseNet(String s) {
        if (s == null) {
            return null;
        }
        int slash = s.indexOf('/');
        InetAddress a = parseIp(slash < 0 ? s : s.substring(0, slash));
        if (a == null) {
            return null;
        }
        byte[] b = a.getAddress();
        int prefix = b.length * 8;
        if (slash >= 0) {
            if (b.length == 4 && ip(s, slash).indexOf(':') >= 0) {
                return null; // IPv4-mapped mit Prefix: die Prefix-Länge wäre mehrdeutig (96 + n)
            }
            String p = s.substring(slash + 1);
            if (!PREFIX.matcher(p).matches()) {
                return null;
            }
            prefix = Integer.parseInt(p);
            if (prefix == 0 || prefix > b.length * 8) { // /0 würde jeden Peer vertrauen
                return null;
            }
        }
        return new Net(b, prefix);
    }

    private static String ip(String s, int slash) {
        return s.substring(0, slash);
    }

    public boolean contains(InetAddress a) {
        byte[] x = a.getAddress();
        for (Net n : nets) {
            if (n.addr().length == x.length && matches(n.addr(), x, n.prefix())) {
                return true;
            }
        }
        return false;
    }

    private static boolean matches(byte[] net, byte[] x, int prefix) {
        int full = prefix / 8;
        for (int i = 0; i < full; i++) {
            if (net[i] != x[i]) {
                return false;
            }
        }
        int rest = prefix % 8;
        if (rest == 0) {
            return true;
        }
        int mask = (0xFF << (8 - rest)) & 0xFF;
        return (net[full] & mask) == (x[full] & mask);
    }

    /**
     * Strenger Parser für IP-Literale, ohne Zone, ohne Klammern, ohne DNS. {@code null} bei allem anderen.
     * IPv4-mapped IPv6 ({@code ::ffff:1.2.3.4}) ergibt eine IPv4-Adresse.
     */
    static InetAddress parseIp(String s) {
        if (s == null) {
            return null;
        }
        try {
            if (V4.matcher(s).matches()) {
                byte[] b = v4(s);
                return b == null ? null : InetAddress.getByAddress(b);
            }
            if (s.indexOf(':') < 0) {
                return null;
            }
            byte[] b = v6(s);
            return b == null ? null : InetAddress.getByAddress(b);
        } catch (UnknownHostException e) {
            return null; // getByAddress mit Bytes schlägt nur bei falscher Länge fehl
        }
    }

    private static byte[] v4(String s) {
        byte[] b = new byte[4];
        String[] parts = s.split("\\.");
        for (int i = 0; i < 4; i++) {
            int v = Integer.parseInt(parts[i]);
            if (v > 255) {
                return null;
            }
            b[i] = (byte) v;
        }
        return b;
    }

    private static byte[] v6(String s) {
        int dbl = s.indexOf("::");
        if (dbl >= 0 && s.indexOf("::", dbl + 1) >= 0) {
            return null;
        }
        List<Integer> head = new ArrayList<>();
        List<Integer> tail = new ArrayList<>();
        String h = dbl < 0 ? s : s.substring(0, dbl);
        String t = dbl < 0 ? "" : s.substring(dbl + 2);
        if (!groups(h, head, dbl < 0) || (dbl >= 0 && !groups(t, tail, true))) {
            return null;
        }
        int total = head.size() + tail.size();
        if (dbl < 0 ? total != 8 : total > 7) {
            return null;
        }
        byte[] b = new byte[16];
        int pos = 0;
        for (int g : head) {
            b[pos++] = (byte) (g >> 8);
            b[pos++] = (byte) g;
        }
        pos = 16 - tail.size() * 2;
        for (int g : tail) {
            b[pos++] = (byte) (g >> 8);
            b[pos++] = (byte) g;
        }
        return b;
    }

    /** Gruppen getrennt durch ':'. Ein IPv4-Ende zählt als zwei Gruppen, nur wenn {@code lastMayBeV4}. */
    private static boolean groups(String s, List<Integer> out, boolean lastMayBeV4) {
        if (s.isEmpty()) {
            return true;
        }
        String[] parts = s.split(":", -1);
        for (int i = 0; i < parts.length; i++) {
            String p = parts[i];
            if (i == parts.length - 1 && p.indexOf('.') >= 0) {
                byte[] b = lastMayBeV4 && V4.matcher(p).matches() ? v4(p) : null;
                if (b == null) {
                    return false;
                }
                out.add(((b[0] & 0xFF) << 8) | (b[1] & 0xFF));
                out.add(((b[2] & 0xFF) << 8) | (b[3] & 0xFF));
            } else if (HEX.matcher(p).matches()) {
                out.add(Integer.parseInt(p, 16));
            } else {
                return false;
            }
        }
        return true;
    }
}
