package yb.kernel.gdpr;

import com.fasterxml.jackson.databind.JsonNode;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.UUID;

/**
 * Das Modul sagt dem Kernel, wie seine Daten eines Users exportiert und gelöscht werden.
 * Beide Methoden laufen in einer tx des Moduls, unter dessen Rolle, mit {@code app.user_id = user}.
 */
public interface GdprHook {

    /** Alle Daten des Users als JSON. Wirft die Methode, gibt es keinen Export. */
    JsonNode export(UUID user, Connection c) throws SQLException;

    /**
     * Löscht die Daten des Users. <b>Muss idempotent sein</b>: Ein zweiter Aufruf ist kein Fehler und ohne Effekt,
     * denn der Job wird nach einem Fehler oder Absturz wiederholt.
     */
    void delete(UUID user, DeleteOptions opts, Connection c) throws SQLException;
}
