package yb.mod.connections;

import java.util.List;

/** Models der Templates. */
public final class ConnectionsViews {

    private ConnectionsViews() {
    }

    /** Eine Gegenseite: Id (immer eine UUID aus der DB) und Anzeigename (Kurz-Id, wenn kein Profil). */
    public record Row(String id, String name) {
    }

    public record Lists(List<Row> incoming, List<Row> outgoing, List<Row> connected) {
    }
}
