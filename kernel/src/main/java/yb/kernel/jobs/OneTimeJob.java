package yb.kernel.jobs;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.Objects;

/**
 * Ein einmaliger Job. {@code name} ist {@code <modul>.<name>}, {@code type} ein Record (wird als JSON gespeichert).
 * Der Handler läuft in einer eigenen Transaktion unter der Rolle des Moduls.
 */
public record OneTimeJob<T extends Record>(String name, Class<T> type, Handler<T> handler) {

    @FunctionalInterface
    public interface Handler<T> {
        void run(T data, Connection c) throws SQLException;
    }

    public OneTimeJob {
        Objects.requireNonNull(name, "name");
        Objects.requireNonNull(type, "type");
        Objects.requireNonNull(handler, "handler");
    }
}
