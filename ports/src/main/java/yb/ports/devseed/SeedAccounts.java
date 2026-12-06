package yb.ports.devseed;

import java.util.Optional;
import java.util.UUID;

/**
 * Seed-Fähigkeit von auth, <b>nur im Mandanten dev</b> registriert und nur für das Modul devseed gedacht (Review-Regel).
 * Sonst legte jeder Aufrufer verifizierte Konten mit beliebigem Passwort an.
 */
public interface SeedAccounts {

    /**
     * Legt ein verifiziertes Konto (Rolle {@code user}) über den normalen Hash-Weg an, ohne Mail.
     * Gibt es den Handle schon, kommt dessen Id zurück und nichts wird geändert.
     */
    UUID createVerified(String handle, String email, String password);

    Optional<UUID> findByHandle(String handle);
}
