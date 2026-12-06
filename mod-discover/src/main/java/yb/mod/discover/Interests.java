package yb.mod.discover;

import java.util.ArrayList;
import java.util.List;

/**
 * Interessen-Ids (smallint) zu Slugs. profile vergibt die Ids in {@code db/profile/001.sql} in genau dieser
 * Reihenfolge (Identity ab 1), discover darf die Tabelle nicht lesen und kennt sie darum hier. Unbekannte Ids
 * (neuere Migrationen von profile) werden übersprungen. Offen: ein Port in profile für die Liste (docs/decisions.md).
 */
final class Interests {

    private static final List<String> SLUGS = List.of(
            "music", "movies", "series", "books", "travel", "hiking", "cycling", "running", "swimming",
            "fitness", "yoga", "football", "tennis", "climbing", "skiing", "dancing", "cooking", "baking",
            "wine", "coffee", "photography", "painting", "theatre", "concerts", "festivals", "gaming",
            "boardgames", "technology", "programming", "gardening", "animals", "dogs", "cats", "fashion",
            "nature", "camping", "volunteering", "languages", "meditation", "cars");

    private Interests() {
    }

    static List<String> slugs(int[] ids) {
        List<String> out = new ArrayList<>(ids.length);
        for (int id : ids) {
            if (id >= 1 && id <= SLUGS.size()) {
                out.add(SLUGS.get(id - 1));
            }
        }
        return List.copyOf(out);
    }
}
