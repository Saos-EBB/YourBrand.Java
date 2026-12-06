package yb.ports.devseed;

import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

/** Seed-Fähigkeit von profile, <b>nur im Mandanten dev</b> registriert und nur für das Modul devseed gedacht. */
public interface SeedProfiles {

    /**
     * Legt ein veröffentlichtes Profil über die normale Schreib-API an (Geburtsdatum, Standort, Interessen).
     * {@code photoIdOrNull} wird nur gesetzt, wenn es nicht null ist.
     */
    void publish(UUID user, String displayName, LocalDate birthDate, double lat, double lon,
                 List<String> interestSlugs, UUID photoIdOrNull);

    /** {@code true}, wenn das Profil des Users veröffentlicht ist. */
    boolean isPublished(UUID user);

    /** {@code true}, wenn das Profil ein Hauptfoto hat. */
    boolean hasPhoto(UUID user);

    /** Setzt das Hauptfoto (die Datei muss dem User gehören und für profile benutzbar sein). */
    void setPhoto(UUID user, UUID photoId);
}
