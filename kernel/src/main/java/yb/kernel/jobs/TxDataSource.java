package yb.kernel.jobs;

import yb.kernel.db.Db;
import yb.kernel.db.DbException;

import javax.sql.DataSource;
import java.io.PrintWriter;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.SQLFeatureNotSupportedException;
import java.util.Set;
import java.util.logging.Logger;

/**
 * DataSource für den SchedulerClient: liefert die Verbindung der laufenden {@code db().tx(...)}.
 * {@code close()} tut nichts, die tx gehört dem Aufrufer. {@code commit}, {@code rollback} und
 * {@code setAutoCommit} sind gesperrt, damit niemand die Transaktion des Moduls beendet.
 */
final class TxDataSource implements DataSource {

    private static final Set<String> FORBIDDEN = Set.of("commit", "rollback", "setAutoCommit");

    @Override
    public Connection getConnection() {
        Connection tx = Db.currentTx().orElseThrow(() ->
                new DbException("jobs().schedule(...) geht nur innerhalb von db().tx(...)"));
        return (Connection) Proxy.newProxyInstance(Connection.class.getClassLoader(), new Class<?>[]{Connection.class},
                (proxy, method, args) -> {
                    if (method.getName().equals("close")) {
                        return null;
                    }
                    if (FORBIDDEN.contains(method.getName())) {
                        throw new IllegalStateException("TxDataSource: " + method.getName() + " ist gesperrt, die tx gehört dem Modul");
                    }
                    try {
                        return method.invoke(tx, args);
                    } catch (InvocationTargetException e) {
                        throw e.getCause();
                    }
                });
    }

    @Override
    public Connection getConnection(String username, String password) {
        throw new UnsupportedOperationException();
    }

    @Override
    public PrintWriter getLogWriter() {
        return null;
    }

    @Override
    public void setLogWriter(PrintWriter out) {
    }

    @Override
    public void setLoginTimeout(int seconds) {
    }

    @Override
    public int getLoginTimeout() {
        return 0;
    }

    @Override
    public Logger getParentLogger() throws SQLFeatureNotSupportedException {
        throw new SQLFeatureNotSupportedException();
    }

    @Override
    public <T> T unwrap(Class<T> iface) {
        throw new UnsupportedOperationException();
    }

    @Override
    public boolean isWrapperFor(Class<?> iface) {
        return false;
    }
}
