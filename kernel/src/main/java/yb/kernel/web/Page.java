package yb.kernel.web;

import yb.kernel.texts.Texts;

import java.util.List;

/**
 * Was jedes Template als {@code @param yb.kernel.web.Page page} bekommt: Texte, Asset-URLs und die Navigation des
 * aktuellen Requests. Pro Request neu gebaut, die Navigation enthält nur Einträge, die der User sehen darf.
 */
public final class Page {

    /** Ein sichtbarer Navigationseintrag: fertiger Text, Pfad und die Zahl dahinter ({@code badge}, null = keine). */
    public record NavLink(String text, String path, String badge) {
        public NavLink(String text, String path) {
            this(text, path, null);
        }

        /**
         * Icon-Schlüssel nach dem Pfad (für {@code kernel/icon.jte}): bekannte Pfade bekommen ein eigenes Icon,
         * alles andere {@code dot}. Rein Darstellung, ändert keine API der Module.
         */
        public String icon() {
            String p = path == null ? "" : path;
            if (p.equals("/")) return "home";
            if (p.startsWith("/discover")) return "compass";
            if (p.startsWith("/connections")) return "heart";
            if (p.startsWith("/chat")) return "message";
            if (p.startsWith("/profile") || p.startsWith("/u/")) return "user";
            if (p.startsWith("/account")) return "settings";
            if (p.startsWith("/logout")) return "logout";
            if (p.startsWith("/login")) return "login";
            if (p.startsWith("/register")) return "userplus";
            if (p.startsWith("/admin")) return "shield";
            if (p.startsWith("/security")) return "ban";
            return "dot";
        }

        /** Eintrag der mobilen Tab-Leiste (zusammen mit Start höchstens 5 Plätze). */
        public boolean tab() {
            String i = icon();
            return i.equals("compass") || i.equals("heart") || i.equals("message") || i.equals("user");
        }

        /** Eintrag im unteren Bereich der Seitenleiste: Konto und Abmelden. */
        public boolean bottom() {
            String i = icon();
            return i.equals("settings") || i.equals("logout");
        }
    }

    private final Texts texts;
    private final String lang;
    private final String tenantName;
    private final String title;
    private final StaticAssets assets;
    private final List<NavLink> nav;
    private final String currentPath;

    Page(Texts texts, String tenantName, String title, StaticAssets assets, List<NavLink> nav) {
        this(texts, tenantName, title, assets, nav, "");
    }

    Page(Texts texts, String tenantName, String title, StaticAssets assets, List<NavLink> nav, String currentPath) {
        this.currentPath = currentPath == null ? "" : currentPath;
        this.texts = texts;
        this.lang = texts.defaultLanguage();
        this.tenantName = tenantName;
        this.title = title;
        this.assets = assets;
        this.nav = List.copyOf(nav);
    }

    /** Der Text zu {@code key} in der Standardsprache, {@code {0}} … durch {@code args} ersetzt. */
    public String t(String key, Object... args) {
        return texts.get(lang, key, args);
    }

    /** Die Sprache der Seite (Standardsprache des Mandanten). */
    public String lang() {
        return lang;
    }

    /** Der Name des Mandanten aus {@code tenant.json}. */
    public String tenantName() {
        return tenantName;
    }

    /** Der Inhalt von {@code <title>}: der Mandantenname, bei Fehlerseiten {@code status – titel – mandant}. */
    public String title() {
        return title;
    }

    /**
     * URL einer statischen Datei {@code <modul>/<pfad>} mit Inhalts-Hash ({@code /static/…?v=…}). Nur mit Hash
     * cacht der Browser sie unbegrenzt, jede Änderung der Datei ergibt eine neue URL.
     */
    public String asset(String name) {
        return assets.url(name);
    }

    /** URL der Theme-CSS des Mandanten (Farben als CSS-Variablen). */
    public String themeUrl() {
        return assets.url(StaticAssets.THEME);
    }

    /** Die Navigationseinträge, die der aktuelle User sehen darf, in Reihenfolge. */
    public List<NavLink> nav() {
        return nav;
    }

    private static final java.util.Set<String> AUTH_PATHS =
            java.util.Set.of("/login", "/register", "/reset", "/reset/confirm", "/verify", "/device/confirm");

    /**
     * Ob die Seite im zentrierten Anmelde-Layout (ohne Seitenleiste) erscheint: nur auf den Anmelde-Pfaden und nur
     * für Gäste (die Navigation enthält dann "Anmelden", einen Eintrag nur für Gäste).
     */
    public boolean authLayout() {
        return AUTH_PATHS.contains(currentPath) && nav.stream().anyMatch(l -> "/login".equals(l.path()));
    }

    /** Ob {@code path} der aktuelle Pfad ist oder ein Oberpfad davon ({@code /} nur bei genau {@code /}). */
    public boolean active(String path) {
        if (path == null || path.isEmpty()) {
            return false;
        }
        return path.equals("/") ? currentPath.equals("/") : currentPath.equals(path) || currentPath.startsWith(path + "/");
    }
}
