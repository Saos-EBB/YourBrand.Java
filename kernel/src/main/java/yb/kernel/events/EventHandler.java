package yb.kernel.events;

import java.sql.Connection;
import java.sql.SQLException;

/** Abonnent eines Event-Typs. Bei {@code emit} ist {@code c} die Verbindung des Auslösers, bei {@code later} eine eigene tx. */
@FunctionalInterface
public interface EventHandler<E extends Record> {

    void handle(E event, Connection c) throws SQLException;
}
