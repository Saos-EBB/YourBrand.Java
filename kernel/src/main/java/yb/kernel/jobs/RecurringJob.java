package yb.kernel.jobs;

import java.sql.Connection;
import java.sql.SQLException;
import java.time.Duration;
import java.util.Objects;

/**
 * Ein wiederkehrender Job, entweder mit festem Takt ({@link #every}) oder Cron ({@link #cron}).
 * {@code name} ist {@code <modul>.<name>}. Der Handler läuft in einer eigenen Transaktion unter der Rolle des Moduls.
 */
public record RecurringJob(String name, Duration every, String cron, Handler handler) {

    @FunctionalInterface
    public interface Handler {
        void run(Connection c) throws SQLException;
    }

    public RecurringJob {
        Objects.requireNonNull(name, "name");
        Objects.requireNonNull(handler, "handler");
        if ((every == null) == (cron == null)) {
            throw new IllegalArgumentException("RecurringJob " + name + ": genau eins von every und cron");
        }
        if (every != null && (every.isNegative() || every.isZero())) {
            throw new IllegalArgumentException("RecurringJob " + name + ": every muss positiv sein");
        }
    }

    /** Fester Takt: nach jedem Lauf {@code every} warten. */
    public static RecurringJob every(String name, Duration every, Handler handler) {
        return new RecurringJob(name, every, null, handler);
    }

    /** Cron-Ausdruck im Format von db-scheduler (Sekunde Minute Stunde Tag Monat Wochentag). */
    public static RecurringJob cron(String name, String cron, Handler handler) {
        return new RecurringJob(name, null, cron, handler);
    }
}
