package yb.mod.discover;

import java.util.List;
import java.util.regex.Pattern;

/**
 * Präferenzen eines Users. {@code wants} wird nur gespeichert (wen man sucht, sensibel), noch nicht gefiltert,
 * bis profile ein Geschlecht hat (siehe docs/decisions.md).
 */
record Preferences(int radiusKm, int ageMin, int ageMax, List<String> wants) {

    static final Pattern WANT = Pattern.compile("^[a-z_]{1,30}$");

    static final Preferences DEFAULTS = new Preferences(50, 18, 99, List.of());

    /** Gültig: Radius 5 bis 500, Alter 18 bis 120 mit min <= max, höchstens 10 Werte {@code [a-z_]{1,30}} ohne Doppelte. */
    boolean valid() {
        if (radiusKm < 5 || radiusKm > 500 || ageMin < 18 || ageMax < ageMin || ageMax > 120 || wants == null
                || wants.size() > 10) {
            return false;
        }
        for (String w : wants) {
            if (w == null || !WANT.matcher(w).matches()) {
                return false;
            }
        }
        return wants.stream().distinct().count() == wants.size();
    }
}
