package yb.mod.devseed;

/** Model der Seite {@code /devseed}: gefundene und erwartete Seed-User, ob connections und chat aktiv sind. */
public record DevseedView(int found, int expected, boolean connections, boolean chat) {
}
