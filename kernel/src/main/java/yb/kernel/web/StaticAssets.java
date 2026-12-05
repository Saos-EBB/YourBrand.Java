package yb.kernel.web;

import io.javalin.http.Context;
import yb.kernel.config.ConfigException;
import yb.kernel.config.TenantConfig;
import yb.kernel.http.ApiError;

import java.io.IOException;
import java.io.InputStream;
import java.net.JarURLConnection;
import java.net.URISyntaxException;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;

/**
 * Statische Dateien unter {@code /static/<modul>/…}, nur aus dem Classpath-Ordner {@code static/<modul>/} des Moduls.
 * Kein Verzeichnis-Listing, keine {@code ..}, nichts Kodiertes: Jeder Pfad, der nicht auf {@link #NAME} passt oder dessen
 * Treffer keine reguläre Datei ist, ist 404. {@code kernel/theme.css} wird aus dem Theme des Mandanten erzeugt.
 */
final class StaticAssets {

    static final String PREFIX = "/static/";
    static final String THEME = "kernel/theme.css";
    /** {@code <modul>/<segment>(/<segment>)*}, Segmente aus Buchstaben, Ziffern, {@code . _ -}, nie {@code .} oder {@code ..}. */
    static final Pattern NAME = Pattern.compile("^[a-z][a-z0-9_]*(/[A-Za-z0-9._-]{1,100}){1,8}$");
    private static final Pattern HEX = Pattern.compile("^#([0-9a-fA-F]{3}|[0-9a-fA-F]{6})$");
    private static final int HASH_LENGTH = 12;
    private static final String IMMUTABLE = "public, max-age=31536000, immutable";

    /** Eine geladene Datei: Inhalt, Content-Type und kurzer sha256 für die URL. */
    record Asset(byte[] bytes, String contentType, String hash) {
    }

    private static final Map<String, String> TYPES = Map.ofEntries(
            Map.entry("js", "text/javascript; charset=utf-8"), Map.entry("mjs", "text/javascript; charset=utf-8"),
            Map.entry("css", "text/css; charset=utf-8"), Map.entry("svg", "image/svg+xml"),
            Map.entry("png", "image/png"), Map.entry("jpg", "image/jpeg"), Map.entry("jpeg", "image/jpeg"),
            Map.entry("gif", "image/gif"), Map.entry("webp", "image/webp"), Map.entry("ico", "image/x-icon"),
            Map.entry("woff2", "font/woff2"), Map.entry("woff", "font/woff"), Map.entry("json", "application/json"),
            Map.entry("txt", "text/plain; charset=utf-8"));

    private final Map<String, ClassLoader> loaders;
    private final byte[] theme;
    private final boolean dev;
    private final Map<String, Asset> cache = new ConcurrentHashMap<>();

    StaticAssets(Map<String, ClassLoader> loaders, TenantConfig.Theme theme, boolean dev) {
        this.loaders = Map.copyOf(loaders);
        this.theme = themeCss(theme.withDefaults()).getBytes(StandardCharsets.UTF_8);
        this.dev = dev;
    }

    /** Die CSS-Variablen des Mandanten. Nur geprüfte Hex-Farben kommen hinein. */
    static String themeCss(TenantConfig.Theme t) {
        for (String c : new String[] {t.primary(), t.bg(), t.text()}) {
            if (c == null || !HEX.matcher(c).matches()) {
                throw new ConfigException("theme: '" + c + "' ist keine Hex-Farbe (#rgb oder #rrggbb)");
            }
        }
        return ":root {\n  --primary: " + t.primary() + ";\n  --bg: " + t.bg() + ";\n  --text: " + t.text() + ";\n}\n";
    }

    /** Die Datei {@code <modul>/<pfad>} oder {@code null}, wenn es sie nicht gibt oder der Name nicht erlaubt ist. */
    Asset find(String name) {
        if (name == null || !NAME.matcher(name).matches() || hasDotSegment(name)) {
            return null;
        }
        if (name.equals(THEME)) {
            return asset(theme, name);
        }
        if (!dev) {
            Asset cached = cache.get(name);
            if (cached != null) {
                return cached;
            }
        }
        ClassLoader loader = loaders.get(name.substring(0, name.indexOf('/')));
        if (loader == null) {
            return null;
        }
        byte[] bytes = read(loader.getResource("static/" + name));
        if (bytes == null) {
            return null;
        }
        Asset a = asset(bytes, name);
        if (!dev) {
            cache.put(name, a);
        }
        return a;
    }

    /** {@code /static/<name>?v=<hash>}, für {@code page.asset(name)}. Ein unbekanntes Asset ist ein Fehler im Template. */
    String url(String name) {
        Asset a = find(name);
        if (a == null) {
            throw new IllegalArgumentException("Asset '" + name + "' gibt es nicht");
        }
        return PREFIX + name + "?v=" + a.hash();
    }

    /** Antwort für {@code GET /static/*}: 404 für alles Unbekannte, sonst die Datei mit Cache-Header. */
    void serve(Context ctx) {
        // Der rohe Request-URI: Kodiertes ({@code %2e%2e}, {@code %2f}) passt nie auf NAME und ist 404.
        String uri = ctx.req().getRequestURI();
        Asset a = uri.startsWith(PREFIX) ? find(uri.substring(PREFIX.length())) : null;
        if (a == null) {
            throw new ApiError(404, "http.not_found");
        }
        boolean immutable = !dev && a.hash().equals(ctx.queryParam("v"));
        ctx.header("Cache-Control", immutable ? IMMUTABLE : "no-cache");
        ctx.contentType(a.contentType()).result(a.bytes());
    }

    private static boolean hasDotSegment(String name) {
        for (String s : name.split("/")) {
            if (s.equals(".") || s.equals("..")) {
                return true;
            }
        }
        return false;
    }

    private static Asset asset(byte[] bytes, String name) {
        String ext = name.substring(name.lastIndexOf('.') + 1).toLowerCase(java.util.Locale.ROOT);
        return new Asset(bytes, TYPES.getOrDefault(ext, "application/octet-stream"), hash(bytes));
    }

    private static String hash(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)).substring(0, HASH_LENGTH);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    /** Liest nur reguläre Dateien aus dem Verzeichnis-Classpath ({@code file:}) oder einem JAR ({@code jar:}). */
    private static byte[] read(URL url) {
        if (url == null) {
            return null;
        }
        try {
            switch (url.getProtocol()) {
                case "file" -> {
                    Path p = Path.of(url.toURI());
                    return Files.isRegularFile(p) ? Files.readAllBytes(p) : null;
                }
                case "jar" -> {
                    JarURLConnection c = (JarURLConnection) url.openConnection();
                    c.setUseCaches(false);
                    try (InputStream in = c.getInputStream()) {
                        if (c.getJarEntry().isDirectory()) {
                            return null;
                        }
                        return in.readAllBytes();
                    }
                }
                default -> {
                    return null;
                }
            }
        } catch (IOException | URISyntaxException | RuntimeException e) {
            return null;
        }
    }
}
