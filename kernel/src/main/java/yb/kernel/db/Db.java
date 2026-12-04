package yb.kernel.db;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import yb.kernel.config.TenantConfig;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Collection;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * Der eine App-Pool. Login-Rolle ist {@value #USER}, die selbst keine Rechte hat.
 * An Daten kommt man nur über {@link #tx}, das auf die Rolle des Moduls umschaltet.
 */
public final class Db implements AutoCloseable {

    public static final String USER = "yb_app";

    /** Die Verbindung der laufenden tx. Gebunden heißt: wir sind schon in einer tx. */
    private static final ScopedValue<Connection> CURRENT = ScopedValue.newInstance();

    private final HikariDataSource pool;
    private final Set<String> modules;
    private final String statementTimeoutMs;

    private Db(HikariDataSource pool, Set<String> modules, int statementTimeoutMs) {
        this.pool = pool;
        this.modules = modules;
        this.statementTimeoutMs = String.valueOf(statementTimeoutMs);
    }

    /** Öffnet den Pool. {@code modules} sind die aktiven Module: nur für sie gibt es tx. */
    public static Db open(String tenant, TenantConfig.Db cfg, String password, Collection<String> modules) {
        HikariConfig hc = new HikariConfig();
        hc.setJdbcUrl(cfg.url());
        hc.setUsername(USER);
        hc.setPassword(password);
        hc.setMaximumPoolSize(cfg.poolSize());
        hc.setAutoCommit(false);
        hc.setPoolName("yb-" + tenant);
        hc.addDataSourceProperty("ApplicationName", "yb-" + tenant);
        try {
            return new Db(new HikariDataSource(hc), Set.copyOf(modules), cfg.statementTimeoutMs());
        } catch (RuntimeException e) {
            throw new DbException("App-Pool konnte nicht geöffnet werden: " + e.getMessage(), e);
        }
    }

    /**
     * Führt {@code fn} in einer Transaktion unter der Rolle des Moduls aus.
     * Nur für den Kernel; Module bekommen {@link ModuleDb} mit festem Namen.
     */
    public <T> T tx(String module, UUID user, SqlFn<T> fn) {
        if (!modules.contains(module)) {
            throw new DbException("tx für Modul '" + module + "': Modul ist nicht aktiv");
        }
        if (CURRENT.isBound()) {
            throw new DbException("tx für Modul '" + module + "': tx in tx ist nicht erlaubt");
        }
        try (Connection c = pool.getConnection()) {
            try {
                try (Statement s = c.createStatement()) {
                    s.execute("SET LOCAL ROLE " + Ident.quote(module));
                }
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
     * {@code SELECT 1} als yb_app, höchstens 1 s Wartezeit. Läuft in einem eigenen virtuellen Thread,
     * weil eine hängende DB sonst schon beim Holen der Verbindung blockiert.
     */
    public boolean ping() {
        CompletableFuture<Boolean> ok = new CompletableFuture<>();
        Thread.ofVirtual().start(() -> {
            try (Connection c = pool.getConnection(); Statement s = c.createStatement()) {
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

    @Override
    public void close() {
        pool.close();
    }
}
