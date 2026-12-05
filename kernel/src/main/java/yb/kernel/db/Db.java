package yb.kernel.db;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import yb.kernel.config.DbSecrets;
import yb.kernel.config.TenantConfig;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * Die Pools eines Mandanten: ein Kernel-Pool als {@value #KERNEL_USER} (hat selbst keine Rechte auf Daten)
 * und ein Pool pro aktivem Modul, angemeldet als Login-Rolle des Moduls. Keine Rolle ist Mitglied einer
 * anderen, ein Modul-Pool kommt also nur an die eigenen Daten.
 */
public final class Db implements AutoCloseable {

    public static final String KERNEL_USER = "yb_kernel";
    static final int KERNEL_POOL_SIZE = 2;

    /** Die Verbindung der laufenden tx. Gebunden heißt: wir sind schon in einer tx. */
    private static final ScopedValue<Connection> CURRENT = ScopedValue.newInstance();

    private final HikariDataSource kernelPool;
    private final Map<String, HikariDataSource> modulePools;
    private final String statementTimeoutMs;

    private Db(HikariDataSource kernelPool, Map<String, HikariDataSource> modulePools, int statementTimeoutMs) {
        this.kernelPool = kernelPool;
        this.modulePools = modulePools;
        this.statementTimeoutMs = String.valueOf(statementTimeoutMs);
    }

    /**
     * Öffnet den Kernel-Pool und einen Pool pro Modul in {@code modules} (die aktiven Module, nur für sie gibt es tx).
     * Erst nach dem Migrator aufrufen, der legt die Modul-Rollen an. Scheitert ein Pool, sind danach alle zu.
     */
    public static Db open(String tenant, TenantConfig.Db cfg, DbSecrets secrets, Collection<String> modules) {
        return open(tenant, cfg, secrets, modules, 0);
    }

    /**
     * Wie oben, der Kernel-Pool bekommt zusätzlich {@code jobThreads} Verbindungen: Der Job-Scheduler braucht
     * pro laufendem Job eine zum Abschließen, dazu Polling und Heartbeat. Der Health-Check soll nicht warten.
     */
    public static Db open(String tenant, TenantConfig.Db cfg, DbSecrets secrets, Collection<String> modules,
                          int jobThreads) {
        List<HikariDataSource> opened = new ArrayList<>();
        try {
            HikariDataSource kernel = pool(tenant, "kernel", cfg.url(), KERNEL_USER, secrets.kernelPassword(),
                    KERNEL_POOL_SIZE + jobThreads);
            opened.add(kernel);
            Map<String, HikariDataSource> pools = new HashMap<>();
            for (String module : modules) {
                HikariDataSource pool = pool(tenant, module, cfg.url(), module,
                        ModulePasswords.of(secrets.moduleSecret(), module), cfg.poolSizePerModule());
                opened.add(pool);
                pools.put(module, pool);
            }
            return new Db(kernel, Map.copyOf(pools), cfg.statementTimeoutMs());
        } catch (RuntimeException e) {
            opened.forEach(HikariDataSource::close);
            throw e;
        }
    }

    private static HikariDataSource pool(String tenant, String name, String url, String user, String password, int size) {
        String appName = "yb-" + tenant + "-" + name;
        HikariConfig hc = new HikariConfig();
        hc.setJdbcUrl(url);
        hc.setUsername(user);
        hc.setPassword(password);
        hc.setMaximumPoolSize(size);
        hc.setAutoCommit(false);
        hc.setPoolName(appName);
        hc.addDataSourceProperty("ApplicationName", appName);
        try {
            return new HikariDataSource(hc);
        } catch (RuntimeException e) {
            throw new DbException("Pool '" + appName + "' konnte nicht geöffnet werden: " + e.getMessage(), e);
        }
    }

    /**
     * Führt {@code fn} in einer Transaktion auf dem Pool des Moduls aus.
     * Nur für den Kernel; Module bekommen {@link ModuleDb} mit festem Namen.
     */
    public <T> T tx(String module, UUID user, SqlFn<T> fn) {
        HikariDataSource pool = modulePools.get(module);
        if (pool == null) {
            throw new DbException("tx für Modul '" + module + "': Modul ist nicht aktiv");
        }
        if (CURRENT.isBound()) {
            throw new DbException("tx für Modul '" + module + "': tx in tx ist nicht erlaubt");
        }
        try (Connection c = pool.getConnection()) {
            try {
                try (PreparedStatement p = c.prepareStatement(
                        "SELECT set_config('app.user_id', ?, true), set_config('statement_timeout', ?, true)")) {
                    p.setString(1, user == null ? "" : user.toString());
                    p.setString(2, statementTimeoutMs);
                    p.execute();
                }
                T result = ScopedValue.where(CURRENT, c).call(() -> fn.apply(c));
                c.commit();
                return result;
            } catch (Throwable e) {
                try {
                    c.rollback();
                } catch (SQLException rollbackError) {
                    e.addSuppressed(rollbackError);
                }
                throw e;
            }
        } catch (SQLException e) {
            throw new DbException("tx für Modul '" + module + "' fehlgeschlagen: " + e.getMessage(), e);
        }
    }

    /**
     * Führt {@code fn} in einer Transaktion auf dem Kernel-Pool ({@value #KERNEL_USER}) aus, mit gebundener
     * Verbindung (damit {@code Jobs.schedule} in derselben tx einplanen kann). Nur für den Kernel.
     * Wie bei {@link #tx}: tx in tx ist ein Fehler.
     */
    public <T> T kernelTx(SqlFn<T> fn) {
        if (CURRENT.isBound()) {
            throw new DbException("kernelTx: tx in tx ist nicht erlaubt");
        }
        try (Connection c = kernelPool.getConnection()) {
            try {
                try (PreparedStatement p = c.prepareStatement("SELECT set_config('statement_timeout', ?, true)")) {
                    p.setString(1, statementTimeoutMs);
                    p.execute();
                }
                T result = ScopedValue.where(CURRENT, c).call(() -> fn.apply(c));
                c.commit();
                return result;
            } catch (Throwable e) {
                try {
                    c.rollback();
                } catch (SQLException rollbackError) {
                    e.addSuppressed(rollbackError);
                }
                throw e;
            }
        } catch (SQLException e) {
            throw new DbException("kernelTx fehlgeschlagen: " + e.getMessage(), e);
        }
    }

    /** Die Verbindung der laufenden tx auf diesem Thread, leer außerhalb einer tx. */
    public static Optional<Connection> currentTx() {
        return CURRENT.isBound() ? Optional.of(CURRENT.get()) : Optional.empty();
    }

    /** Der Kernel-Pool ({@value #KERNEL_USER}). Nur für den Kernel, z. B. den Job-Scheduler. */
    public DataSource kernelDataSource() {
        return kernelPool;
    }

    /**
     * {@code SELECT 1} über den Kernel-Pool, höchstens 1 s Wartezeit. Läuft in einem eigenen virtuellen Thread,
     * weil eine hängende DB sonst schon beim Holen der Verbindung blockiert.
     */
    public boolean ping() {
        CompletableFuture<Boolean> ok = new CompletableFuture<>();
        Thread.ofVirtual().start(() -> {
            try (Connection c = kernelPool.getConnection(); Statement s = c.createStatement()) {
                c.setNetworkTimeout(Runnable::run, 2000);
                s.execute("SELECT 1");
                ok.complete(true);
            } catch (SQLException | RuntimeException e) {
                ok.complete(false);
            }
        });
        try {
            return ok.get(1, TimeUnit.SECONDS);
        } catch (TimeoutException | ExecutionException e) {
            return false;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    /** Schließt alle Pools. */
    @Override
    public void close() {
        modulePools.values().forEach(HikariDataSource::close);
        kernelPool.close();
    }
}
