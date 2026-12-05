package yb.kernel.ws;

import java.util.UUID;

/**
 * Der WebSocket-Hub im Namen eines Moduls. Wirkt nur auf Verbindungen in dieser JVM.
 * Räume heißen {@code <modul>:<id>}, dazu hat jeder User {@code user:<uuid>}.
 */
public final class WsHub {

    private final WebSockets ws;
    private final String module;

    WsHub(WebSockets ws, String module) {
        this.ws = ws;
        this.module = module;
    }

    /**
     * Sendet {@code {"type":…,"data":…}} an alle Verbindungen im Raum. Erlaubt sind eigene Räume und
     * {@code user:<uuid>}, {@code type} trägt das eigene Präfix. Sonst {@code ModuleException}.
     */
    public void publish(String room, String type, Object data) {
        ws.publish(module, room, type, data);
    }

    /** Nimmt alle Verbindungen des Users in den eigenen Raum auf, z. B. wenn ein neuer Chat entsteht. */
    public void join(UUID userId, String room) {
        ws.join(module, userId, room);
    }

    /** Nimmt alle Verbindungen des Users aus dem eigenen Raum. */
    public void leave(UUID userId, String room) {
        ws.leave(module, userId, room);
    }

    /** Schließt alle Verbindungen des Users (1000), z. B. bei Logout oder Bann. */
    public void disconnect(UUID userId) {
        ws.disconnect(userId);
    }
}
