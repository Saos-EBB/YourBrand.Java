package yb.mod.chat;

import java.util.List;

/** Models der Templates. Alle Texte kommen entschlüsselt, ausgegeben wird nur über {@code ${...}}. */
public final class ChatViews {

    private ChatViews() {
    }

    /**
     * Eine Nachricht. {@code text} ist null, wenn sie gelöscht oder nicht lesbar ist, {@code mediaKind} null ohne Datei.
     */
    public record Message(String id, boolean mine, String text, boolean deleted, boolean unreadable, boolean edited,
                          String mediaId, String mediaKind, String at) {
    }

    /** Eine Unterhaltung: älteste Nachricht der Seite zuerst, {@code olderBefore} ist die Id für "ältere" (sonst null). */
    public record Conversation(String otherId, String name, List<Message> messages, String olderBefore,
                               String readUpto) {
    }

    public record Settings(boolean readReceipts, boolean typing, boolean online) {
    }

    public record Row(String otherId, String name, String last, boolean lastDeleted, boolean lastUnreadable, int unread) {
    }

    public record Overview(List<Row> rows) {
    }
}
