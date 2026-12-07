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
    }

    private final Texts texts;
    private final String lang;
    private final String tenantName;
    private final String title;
    private final StaticAssets assets;
    private final List<NavLink> nav;

    Page(Texts texts, String tenantName, String title, StaticAssets assets, List<NavLink> nav) {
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
}
