package yb.kernel.jobs;

import com.github.kagkarlsson.scheduler.Scheduler;
import com.github.kagkarlsson.scheduler.SchedulerClient;
import com.github.kagkarlsson.scheduler.jdbc.PostgreSqlJdbcCustomization;
import com.github.kagkarlsson.scheduler.serializer.JacksonSerializer;
import com.github.kagkarlsson.scheduler.serializer.Serializer;
import com.github.kagkarlsson.scheduler.task.FailureHandler;
import com.github.kagkarlsson.scheduler.task.Task;
import com.github.kagkarlsson.scheduler.task.helper.OneTimeTask;
import com.github.kagkarlsson.scheduler.task.helper.RecurringTask;
import com.github.kagkarlsson.scheduler.task.helper.Tasks;
import com.github.kagkarlsson.scheduler.task.schedule.Schedule;
import com.github.kagkarlsson.scheduler.task.schedule.Schedules;
import yb.kernel.db.Db;
import yb.kernel.db.DbException;
import yb.kernel.db.SqlFn;
import yb.kernel.module.ModuleException;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Savepoint;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * Jobs aller Module auf db-scheduler. Module registrieren beim Start, danach startet der Kernel den Scheduler
 * auf dem Kernel-Pool. Jeder Handler läuft in {@code db.tx(<modul>, null, …)}, also unter der Rolle des Moduls.
 * Task-Daten sind JSON (JacksonSerializer), nie Java-Serialisierung.
 */
public final class Jobs {

    public static final String TABLE = "kernel.scheduled_tasks";

    static final Pattern NAME = Pattern.compile("^[a-z][a-z0-9_]*\\.[a-z][a-z0-9_]{1,40}$");

    /** Ohne Default-Typing: Jackson löst keine Klassen aus den Daten auf, der Zieltyp kommt vom Task. */
    private static final Serializer SERIALIZER = new JacksonSerializer();

    /** {@code inModuleTx}: Handler läuft in {@code tx(module)}. Nur Kernel-Tasks (Event-Fan-out) laufen ohne. */
    private record OneTime(String module, OneTimeJob<?> job, boolean inModuleTx) {
    }

    /** Handler eines Kernel-Tasks: läuft ohne tx-Hülle und öffnet selbst die nötigen Transaktionen. */
    @FunctionalInterface
    public interface KernelHandler<T> {
        void run(T data);
    }

    private record Recurring(String module, RecurringJob job) {
    }

    private final Map<String, OneTime> oneTime = new LinkedHashMap<>();
    private final Map<String, Recurring> recurring = new LinkedHashMap<>();
    private final Map<String, OneTimeTask<?>> tasks = new LinkedHashMap<>();
    private boolean started;
    private Scheduler scheduler;
    private volatile SchedulerClient client;

    public synchronized void register(String module, OneTimeJob<?> job) {
        checkReserved(module, job.name());
        checkName(module, job.name());
        oneTime.put(job.name(), new OneTime(module, job, !job.withoutTx()));
    }

    /**
     * Nur für den Kernel: ein einmaliger Task im Namen von {@code module}, dessen Handler ohne tx läuft
     * (z. B. {@code <modul>.event}, das pro Abonnent eine eigene tx öffnet).
     */
    public synchronized <T extends Record> void registerKernelTask(String module, String name, Class<T> type,
                                                                   KernelHandler<T> handler) {
        checkName(module, name);
        oneTime.put(name, new OneTime(module, new OneTimeJob<>(name, type, (data, c) -> handler.run(data), true), false));
    }

    public synchronized void register(String module, RecurringJob job) {
        checkReserved(module, job.name());
        checkName(module, job.name());
        recurring.put(job.name(), new Recurring(module, job));
    }

    /** {@code <modul>.event} gehört dem Kernel (Events). */
    private static void checkReserved(String module, String name) {
        if (name.equals(module + ".event")) {
            throw new ModuleException("Modul '" + module + "': Job-Name " + name + " ist für Events reserviert");
        }
    }

    private void checkName(String module, String name) {
        if (started) {
            throw new ModuleException("Modul '" + module + "': Job " + name + " nach dem Start registriert, nur in start(ctx)");
        }
        if (!NAME.matcher(name).matches()) {
            throw new ModuleException("Modul '" + module + "': Job-Name '" + name + "' muss auf " + NAME.pattern() + " passen");
        }
        if (!name.startsWith(module + ".")) {
            throw new ModuleException("Modul '" + module + "': Job " + name + " hat ein fremdes Präfix, erlaubt ist "
                    + module + ".");
        }
        if (oneTime.containsKey(name) || recurring.containsKey(name)) {
            throw new ModuleException("Modul '" + module + "': Job " + name + " ist doppelt");
        }
    }

    /** Startet den Scheduler. Erst nach dem Start aller Module, vor HTTP. */
    public synchronized void start(Db db, int threads, JobSettings settings) {
        started = true;
        List<Task<?>> known = new ArrayList<>();
        for (OneTime o : oneTime.values()) {
            OneTimeTask<?> task = oneTimeTask(db, o, settings);
            tasks.put(o.job().name(), task);
            known.add(task);
        }
        List<RecurringTask<Void>> startTasks = new ArrayList<>();
        for (Recurring r : recurring.values()) {
            RecurringTask<Void> task = Tasks.recurring(r.job().name(), schedule(r.job()))
                    .execute((instance, ctx) -> {
                        if (r.job().withoutTx()) {
                            try {
                                r.job().handler().run(null);
                            } catch (SQLException e) {
                                throw new DbException("Job " + r.job().name() + " fehlgeschlagen: " + e.getMessage(), e);
                            }
                            return;
                        }
                        inTx(db, r.module(), c -> {
                            r.job().handler().run(c);
                            return null;
                        });
                    });
            startTasks.add(task); // startTasks() trägt sie selbst als bekannte Tasks ein
        }
        scheduler = Scheduler.create(db.kernelDataSource(), known)
                .startTasks(startTasks)
                .threads(threads)
                .pollingInterval(settings.pollingInterval())
                .shutdownMaxWait(settings.shutdownMaxWait())
                .tableName(TABLE)
                .serializer(SERIALIZER)
                .jdbcCustomization(new PostgreSqlJdbcCustomization(false, false))
                // Der Kernel-Pool hat autoCommit=false. Ohne das würde der Scheduler seine Arbeit nie committen.
                .commitWhenAutocommitDisabled(true)
                .build();
        client = SchedulerClient.Builder.create(new TxDataSource(), known)
                .tableName(TABLE)
                .serializer(SERIALIZER)
                .jdbcCustomization(new PostgreSqlJdbcCustomization(false, false))
                .build();
        scheduler.start();
    }

    private static <T extends Record> OneTimeTask<T> oneTimeTask(Db db, OneTime o, JobSettings settings) {
        @SuppressWarnings("unchecked")
        OneTimeJob<T> job = (OneTimeJob<T>) o.job();
        return Tasks.oneTime(job.name(), job.type())
                .onFailure(new FailureHandler.OnFailureRetryLater<>(settings.retryInterval()))
                .execute((instance, ctx) -> {
                    if (!o.inModuleTx()) {
                        runWithoutTx(job, instance.getData());
                        return;
                    }
                    inTx(db, o.module(), c -> {
                        job.handler().run(instance.getData(), c);
                        return null;
                    });
                });
    }

    private static <T extends Record> void runWithoutTx(OneTimeJob<T> job, T data) {
        try {
            job.handler().run(data, null);
        } catch (SQLException e) {
            throw new DbException("Job " + job.name() + " fehlgeschlagen: " + e.getMessage(), e);
        }
    }

    private static void inTx(Db db, String module, SqlFn<Void> fn) {
        db.tx(module, null, fn);
    }

    private static Schedule schedule(RecurringJob job) {
        return job.every() != null ? Schedules.fixedDelay(job.every()) : Schedules.cron(job.cron());
    }

    /** Der Job-Zugang eines Moduls (auch für den Kernel im Namen eines Moduls, z. B. Events). */
    public ModuleJobs forModule(String module) {
        return new ModuleJobs(this, module);
    }

    /** Siehe {@link ModuleJobs#schedule}. */
    <T extends Record> boolean schedule(String module, String name, String id, T data, Instant when) {
        OneTime o = oneTime.get(name);
        if (o == null || !o.module().equals(module)) {
            throw new DbException("Modul '" + module + "': kein eigener einmaliger Job " + name);
        }
        if (!o.job().type().isInstance(data)) {
            throw new DbException("Job " + name + ": Daten müssen vom Typ " + o.job().type().getSimpleName() + " sein");
        }
        Connection tx = Db.currentTx().orElseThrow(() ->
                new DbException("Job " + name + ": schedule(...) geht nur innerhalb von db().tx(...)"));
        SchedulerClient c = client;
        if (c == null) {
            throw new DbException("Job " + name + ": schedule(...) erst nach dem Start aller Module");
        }
        @SuppressWarnings("unchecked")
        OneTimeTask<T> task = (OneTimeTask<T>) tasks.get(name);
        // Savepoint: Legt eine parallele tx dieselbe id gerade an, scheitert unser INSERT am Unique-Key.
        // Ohne Savepoint wäre dann die ganze tx des Moduls abgebrochen.
        try {
            Savepoint sp = tx.setSavepoint();
            try {
                boolean created = c.scheduleIfNotExists(task.instance(id, data), when);
                tx.releaseSavepoint(sp);
                return created;
            } catch (RuntimeException e) {
                tx.rollback(sp);
                if (exists(tx, name, id)) {
                    return false;
                }
                throw e;
            }
        } catch (SQLException e) {
            throw new DbException("Job " + name + ": schedule(...) fehlgeschlagen: " + e.getMessage(), e);
        }
    }

    private static boolean exists(Connection tx, String name, String id) throws SQLException {
        try (PreparedStatement p = tx.prepareStatement(
                "SELECT 1 FROM " + TABLE + " WHERE task_name = ? AND task_instance = ?")) {
            p.setString(1, name);
            p.setString(2, id);
            try (ResultSet rs = p.executeQuery()) {
                return rs.next();
            }
        }
    }

    /** Stoppt den Scheduler und lässt laufende Jobs bis {@code shutdownMaxWait} zu Ende laufen. */
    public synchronized void stop() {
        started = true; // nach einem Startabbruch auch keine Registrierung mehr
        if (scheduler != null) {
            scheduler.stop();
            scheduler = null;
        }
    }
}
