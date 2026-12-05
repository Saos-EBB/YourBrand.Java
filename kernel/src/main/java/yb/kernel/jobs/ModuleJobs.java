package yb.kernel.jobs;

import java.time.Instant;

/** Job-Zugang eines Moduls: plant nur eigene Jobs ein, und nur in der laufenden {@code db().tx(...)}. */
public final class ModuleJobs {

    private final Jobs jobs;
    private final String module;

    /** Wird nur vom Kernel erzeugt. */
    public ModuleJobs(Jobs jobs, String module) {
        this.jobs = jobs;
        this.module = module;
    }

    /**
     * Plant den einmaligen Job {@code name} mit {@code id} für {@code when} ein, in der laufenden Transaktion:
     * Bei Rollback gibt es keinen Job. Gibt es {@code name}/{@code id} schon, passiert nichts ({@code false}).
     */
    public <T extends Record> boolean schedule(String name, String id, T data, Instant when) {
        return jobs.schedule(module, name, id, data, when);
    }
}
