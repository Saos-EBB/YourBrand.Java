package yb.kernel.db;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import yb.kernel.PostgresTest;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

class RolesTest extends PostgresTest {

    @BeforeAll
    static void setUp() throws SQLException {
        resetDb();
        Migrator.run(PG.getJdbcUrl(), secrets().migratorPassword(), List.of("testa", "testb"));
    }

    @Test
    void appRoleHasNoPowers() throws SQLException {
        assertEquals(List.of("false|false|false"), rows("""
                SELECT rolsuper || '|' || rolcreaterole || '|' || has_database_privilege(oid, 'yb', 'CREATE')
                FROM pg_roles WHERE rolname = 'yb_app'"""));
    }

    @Test
    void moduleMembershipsAreSetOnlyNotInherited() throws SQLException {
        assertEquals(List.of("testa|false|true", "testb|false|true"), rows("""
                SELECT r.rolname || '|' || m.inherit_option || '|' || m.set_option
                FROM pg_auth_members m
                JOIN pg_roles r ON r.oid = m.roleid
                JOIN pg_roles u ON u.oid = m.member
                WHERE u.rolname = 'yb_app'
                ORDER BY r.rolname"""));
    }

    private static List<String> rows(String sql) throws SQLException {
        List<String> result = new ArrayList<>();
        try (Connection c = superuser(); Statement s = c.createStatement(); ResultSet rs = s.executeQuery(sql)) {
            while (rs.next()) {
                result.add(rs.getString(1));
            }
        }
        return result;
    }
}
