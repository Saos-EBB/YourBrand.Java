package yb.kernel;

import yb.kernel.config.DbSecrets;
import yb.kernel.config.TenantConfig;
import yb.kernel.crypto.Crypto;
import yb.kernel.jobs.JobSettings;
import yb.kernel.module.Module;

import java.nio.file.Path;

/** Brücke für Tests anderer Module (liegt im Test-JAR des Kernels, nicht im Produktionscode). */
public final class TestKernel {

    private TestKernel() {
    }

    /** Startet den Kernel mit vorgegebenen Modulen und Mandanten-Ordner ({@code tenantDir} darf null sein). */
    public static Kernel start(TenantConfig cfg, DbSecrets secrets, Crypto crypto, Path tenantDir,
                               Iterable<Module> modules) {
        return Kernel.start(cfg, secrets, crypto, tenantDir, modules);
    }

    /** Wie oben, mit kurzem Polling-Intervall des Schedulers: Tests warten nicht 10 s auf jeden Job. */
    public static Kernel startFastJobs(TenantConfig cfg, DbSecrets secrets, Crypto crypto, Path tenantDir,
                                       Iterable<Module> modules) {
        return Kernel.start(cfg, secrets, crypto, tenantDir, modules, new JobSettings(
                java.time.Duration.ofMillis(200), JobSettings.DEFAULT.retryInterval(),
                JobSettings.DEFAULT.shutdownMaxWait()));
    }
}
