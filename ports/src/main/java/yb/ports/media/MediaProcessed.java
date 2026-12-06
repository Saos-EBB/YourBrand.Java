package yb.ports.media;

import java.util.UUID;

/**
 * Die Transkodierung einer Datei ist fertig. {@code ok = false}: die Datei wurde abgelehnt (kaputt, falscher Typ,
 * zu groß, Budget). Nur das Modul media löst dieses Event aus.
 */
public record MediaProcessed(UUID fileId, UUID ownerId, boolean ok) {
}
