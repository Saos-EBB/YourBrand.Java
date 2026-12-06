package yb.ports.devseed;

import java.util.UUID;

/** Seed-Fähigkeit von chat, <b>nur im Mandanten dev</b> registriert und nur für das Modul devseed gedacht. */
public interface SeedChat {

    /** Sendet über den normalen Sendeweg (Verbindung nötig, Filter, Rate-Limit, WebSocket-Hinweis). */
    void send(UUID from, UUID to, String text);
}
