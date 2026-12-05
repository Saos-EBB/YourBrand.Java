package yb.kernel;

import org.junit.jupiter.api.Test;
import yb.kernel.config.TenantConfig;
import yb.kernel.jobs.RecurringJob;
import yb.kernel.module.Module;

import java.net.ServerSocket;
import java.sql.SQLException;
import java.time.Duration;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static yb.kernel.JobsTest.FAST;
import static yb.kernel.JobsTest.await;

/** Scheitert der Start nach dem Scheduler (hier: HTTP-Port belegt), wird der Scheduler wieder gestoppt. */
class JobsStartAbortTest extends PostgresTest {

    private static long schedulerThreads() {
        return Thread.getAllStackTraces().keySet().stream()
                .filter(t -> t.isAlive() && t.getName().startsWith("db-scheduler")).count();
    }

    @Test
    void schedulerIsStoppedWhenStartAborts() throws Exception {
        resetDb();
        await(() -> schedulerThreads() == 0, "Scheduler-Threads aus anderen Tests laufen noch");
        Module m = new JobsTest.M("testa", ctx -> ctx.job(RecurringJob.every("testa.tick", Duration.ofMillis(100), c -> { })));

        try (ServerSocket busy = new ServerSocket(0)) {
            TenantConfig t = tenant("abort", List.of("testa"));
            TenantConfig cfg = new TenantConfig(t.slug(), t.name(),
                    new TenantConfig.Http(busy.getLocalPort(), t.http().maxRequestBytes(), t.http().limits(),
                            t.http().allowedOrigins()),
                    t.db(), t.jobs(), t.ws(), t.texts(), t.modules(), t.config());
            assertThrows(RuntimeException.class, () -> Kernel.start(cfg, secrets(), crypto(), List.of(m), FAST));
        }

        await(() -> schedulerThreads() == 0, "Scheduler-Threads laufen nach dem Startabbruch weiter");
    }
}
