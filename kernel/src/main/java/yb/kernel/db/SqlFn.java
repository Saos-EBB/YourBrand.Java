package yb.kernel.db;

import java.sql.Connection;
import java.sql.SQLException;

/** Arbeit innerhalb einer Transaktion. Eine SQLException wird zur ungeprüften {@link DbException}. */
@FunctionalInterface
public interface SqlFn<T> {

    T apply(Connection c) throws SQLException;
}
