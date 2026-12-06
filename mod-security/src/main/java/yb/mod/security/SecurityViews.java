package yb.mod.security;

import java.util.List;

/** Models der Templates. */
public final class SecurityViews {

    private SecurityViews() {
    }

    /** Die Ids der blockierten User, neueste zuerst. */
    public record Blocks(List<String> blocked) {
    }

    /** Eine Zeile der Warteschlange. */
    public record CaseRow(String id, String kind, String category, String module, String createdAt) {
    }

    /** Die Warteschlange, {@code kind} ist der aktive Filter oder null. */
    public record Cases(List<CaseRow> rows, String kind) {
    }

    /** Ein Eintrag im Fall-Protokoll. */
    public record Event(String action, String actorId, String reason, String at) {
    }

    /** Ein Fall mit Protokoll. {@code mediaKind} ist photo, audio, video oder null. */
    public record CaseDetail(String id, String kind, String category, String source, String module, String refId,
                             String subjectId, String reporterId, String status, String createdAt, String note,
                             String mediaKind, boolean open, boolean reviewable, List<Event> events) {
    }
}
