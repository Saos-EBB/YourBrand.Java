package yb.kernel.jobs;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.Objects;

/**
 * Ein einmaliger Job. {@code name} ist {@code <modul>.<name>}, {@code type} ein Record (wird als JSON gespeichert).
 * Der Handler läuft in einer eigenen Transaktion unter der Rolle des Moduls.
 */
public record OneTimeJob<T extends Record>(String name, Class<T> type, Handler<T> handler, boolean withoutTx) {

    /** Mit tx: der Handler bekommt die Verbindung seiner eigenen tx (Normalfall). */
    public OneTimeJob(String name, Class<T> type, Handler<T> handler) {
        this(name, type, handler, false);
    }

    /**
     * Ohne tx: der Handler bekommt {@code c = null} und hält keine Pool-Verbindung. Er öffnet kurze Transaktionen
     * selbst über {@code ctx.db().tx(...)}. Für lange externe Arbeit (Prozesse, Netz), die keine Verbindung blockieren
     * soll. Eine Exception heißt weiterhin Retry. Eingeplant wird auch hier nur in einer tx.
     */
    public static <T extends Record> OneTimeJob<T> withoutTx(String name, Class<T> type, Handler<T> handler) {
        return new OneTimeJob<>(name, type, handler, true);
    }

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
