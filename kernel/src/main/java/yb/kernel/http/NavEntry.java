package yb.kernel.http;

/**
 * Ein Eintrag der Navigation, den ein Modul mit {@code ctx.nav(...)} anmeldet. {@code textKey} ist ein Text-Key des
 * Moduls, {@code access} bestimmt, wer den Eintrag sieht, {@code order} die Reihenfolge (aufsteigend).
 */
public record NavEntry(String module, String textKey, String path, Access access, int order,
                       yb.kernel.web.NavBadge badge) {
    public NavEntry(String module, String textKey, String path, Access access, int order) {
        this(module, textKey, path, access, order, null);
    }
}
