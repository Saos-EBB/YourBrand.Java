package yb.kernel.web;

import java.util.UUID;

/**
 * Zahl hinter einem Navigationseintrag (z. B. ungelesene Nachrichten). Der Kernel ruft sie pro Seite einmal und nur
 * für einen angemeldeten User und einen sichtbaren Eintrag. Läuft auf dem Request-Thread, muss also billig sein
 * (eine Abfrage). Wirft sie, rendert die Seite ohne Zahl (WARN). 0 oder weniger zeigt nichts.
 */
@FunctionalInterface
public interface NavBadge {
    int count(UUID user) throws Exception;
}
