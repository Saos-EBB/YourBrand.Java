package yb.ports.devseed;

import java.util.UUID;

/** Seed-Fähigkeit von media, <b>nur im Mandanten dev</b> registriert und nur für das Modul devseed gedacht. */
public interface SeedMedia {

    /** Nimmt ein PNG wie einen Upload ({@code kind=photo, purpose=profile}) entgegen. Die Datei ist danach {@code pending}. */
    UUID importPhoto(UUID owner, byte[] png);

    /** Ein eigenes Profil-Foto des Users, das nicht abgelehnt ist (pending oder approved), falls es eins gibt. */
    java.util.Optional<UUID> findProfilePhoto(UUID owner);

    /** {@code true}, sobald die Datei {@code approved} ist (Transkodierung fertig, in dev mit autoApprove). */
    boolean isApproved(UUID file);
}
