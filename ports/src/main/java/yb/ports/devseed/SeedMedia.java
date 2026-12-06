package yb.ports.devseed;

import java.util.UUID;

/** Seed-Fähigkeit von media, <b>nur im Mandanten dev</b> registriert und nur für das Modul devseed gedacht. */
public interface SeedMedia {

    /** Nimmt ein PNG wie einen Upload ({@code kind=photo, purpose=profile}) entgegen. Die Datei ist danach {@code pending}. */
    UUID importPhoto(UUID owner, byte[] png);

    /** {@code true}, sobald die Datei {@code approved} ist (Transkodierung fertig, in dev mit autoApprove). */
    boolean isApproved(UUID file);
}
