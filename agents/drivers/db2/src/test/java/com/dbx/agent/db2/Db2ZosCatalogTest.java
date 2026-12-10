package com.dbx.agent.db2;

import com.dbx.agent.ColumnInfo;
import com.dbx.agent.ForeignKeyInfo;
import com.dbx.agent.MetadataListConstraints;
import com.dbx.agent.ObjectSource;
import com.dbx.agent.TableInfo;
import com.dbx.agent.test.TestSupport;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The z/OS catalogue surface differs from LUW in ways that only a live
 * subsystem reveals: SYSSCHEMATA does not exist there, DEFAULT is a one-letter
 * source code rather than the value, and CURRENT_SERVER must be spelled with a
 * space. These tests pin the SQL each branch selects so a future edit cannot
 * silently send the LUW statement to z/OS again.
 */
class Db2ZosCatalogTest {

    @Test
    void zosSchemaListingUsesBaseCatalogUnionInsteadOfMissingSysschemata() {
        Db2Agent agent = new Db2Agent();
        zosCatalog(agent);
        AtomicReference<String> executedSql = new AtomicReference<>();
        List<String> captured = new ArrayList<>();
        TestSupport.setPrivateConnection(agent, statementConnection(executedSql, captured, rows(
            value("A0C0FOU"), value("CNITEM"))));

        List<String> schemas = agent.listSchemas();

        assertEquals(Arrays.asList("A0C0FOU", "CNITEM"), schemas);
        String sql = executedSql.get();
        assertFalse(sql.contains("SYSIBM.SYSSCHEMATA"), "SYSSCHEMATA does not exist on z/OS");
        assertTrue(sql.contains("SYSIBM.SYSTABLES"));
        assertTrue(sql.contains("SYSIBM.SYSVIEWS"));
        assertTrue(sql.contains("SYSIBM.SYSROUTINES"));
        // z/OS rejects "SELECT S FROM (...) T", so the union must stay unwrapped.
        assertFalse(sql.contains(") T"), "z/OS cannot reference a derived-table alias");
    }

    @Test
    void zosDatabasesUsesSpacedSpecialRegister() {
        Db2Agent agent = new Db2Agent();
        zosCatalog(agent);
        AtomicReference<String> executedSql = new AtomicReference<>();
        List<String> captured = new ArrayList<>();
        TestSupport.setPrivateConnection(agent, statementConnection(executedSql, captured, rows(value("DSN4"))));

        agent.listDatabases();

        assertEquals("SELECT CURRENT SERVER FROM SYSIBM.SYSDUMMY1", executedSql.get());
    }

    @Test
    void zosColumnsReadDefaultValueNotTheSourceCode() {
        Db2Agent agent = new Db2Agent();
        zosCatalog(agent);
        // First statement is the primary-key lookup, second is the column list.
        TestSupport.setPrivateConnection(agent, sequentialPreparedConnection(
            new ArrayList<>(),
            rows(),
            rows(row("NAME", "ITEM_NBR", "TYPENAME", "INTEGER", "NULLS", "N", "DEFAULT", "",
                     "LENGTH", 4, "SCALE", 0, "REMARKS", ""))));

        List<ColumnInfo> columns = agent.getColumns("CNITEM", "ITEM");

        assertEquals(1, columns.size());
        assertEquals("ITEM_NBR", columns.get(0).getName());
        assertNull(columns.get(0).getColumn_default(), "empty DEFAULTVALUE means no default");
    }

    @Test
    void zosColumnQuerySelectsDefaultValueAliasedAsDefault() {
        Db2Agent agent = new Db2Agent();
        zosCatalog(agent);
        List<String> captured = new ArrayList<>();
        TestSupport.setPrivateConnection(agent, sequentialPreparedConnection(captured,
            rows(),
            rows(row("NAME", "APREUSE_COPYID", "TYPENAME", "INTEGER", "NULLS", "Y", "DEFAULT", "-1",
                     "LENGTH", 4, "SCALE", 0, "REMARKS", ""))));

        List<ColumnInfo> columns = agent.getColumns("ABARONI", "DSN_STATEMNT_TABLE");

        assertEquals("-1", columns.get(0).getColumn_default());
        String columnSql = captured.get(1);
        assertTrue(columnSql.contains("DEFAULTVALUE AS DEFAULT"),
            "z/OS keeps the value in DEFAULTVALUE; DEFAULT is only a source code");
    }

    @Test
    void zosObjectListingReadsRoutinesRatherThanMissingSyscatProcedures() {
        Db2Agent agent = new Db2Agent();
        zosCatalog(agent);
        List<String> captured = new ArrayList<>();
        // listObjects starts from listTables, then appends routines.
        TestSupport.setPrivateConnection(agent, sequentialPreparedConnection(captured,
            rows(row("NAME", "ITEM", "TYPE", "T", "REMARKS", "")),
            rows(row("NAME", "ADMIN_CMD", "'PROCEDURE'", "'PROCEDURE'"))));

        agent.listObjects("SYSPROC");

        assertTrue(captured.stream().anyMatch(sql -> sql.contains("FROM SYSIBM.SYSROUTINES WHERE SCHEMA = ?")),
            "expected a SYSROUTINES lookup, saw " + captured);
        assertTrue(captured.stream().noneMatch(sql -> sql.contains("SYSCAT.PROCEDURES")));
    }

    @Test
    void zosViewSourceCastsTheLobInsteadOfSelectingItDirectly() {
        Db2Agent agent = new Db2Agent();
        zosCatalog(agent);
        List<String> captured = new ArrayList<>();
        TestSupport.setPrivateConnection(agent, sequentialPreparedConnection(captured,
            rows(row("TEXT", "CREATE VIEW CNITEM.ITEM_VW AS SELECT 1 AS ID FROM SYSIBM.SYSDUMMY1"))));

        ObjectSource source = agent.getObjectSource("CNITEM", "ITEM_VW", "VIEW");

        assertEquals("CREATE VIEW CNITEM.ITEM_VW AS SELECT 1 AS ID FROM SYSIBM.SYSDUMMY1", source.getSource());
        String sql = captured.get(0);
        assertTrue(sql.contains("FROM SYSIBM.SYSVIEWS WHERE CREATOR = ?"), sql);
        // z/OS raises SQLCODE -134 when a LOB column is selected without narrowing,
        // and -138 when the CAST is wider than the declared VARCHAR(1500).
        assertTrue(sql.contains("CAST(SUBSTR(TEXT,1,1500) AS VARCHAR(1500))"), sql);
    }

    @Test
    void zosRoutineSourceReadsSysroutinesWithSchemaColumn() {
        Db2Agent agent = new Db2Agent();
        zosCatalog(agent);
        List<String> captured = new ArrayList<>();
        TestSupport.setPrivateConnection(agent, sequentialPreparedConnection(captured,
            rows(row("TEXT", "BEGIN SELECT 1 FROM SYSIBM.SYSDUMMY1; END"))));

        ObjectSource source = agent.getObjectSource("CNITEM", "MY_PROC", "PROCEDURE");

        assertEquals("BEGIN SELECT 1 FROM SYSIBM.SYSDUMMY1; END", source.getSource());
        String sql = captured.get(0);
        assertTrue(sql.contains("FROM SYSIBM.SYSROUTINES WHERE SCHEMA = ?"), sql);
        assertFalse(sql.contains("SYSCAT.ROUTINES"), sql);
    }

    @Test
    void zosConstrainedTableListingFiltersInMemoryInsteadOfQueryingSyscat() {
        Db2Agent agent = new Db2Agent();
        zosCatalog(agent);
        List<String> captured = new ArrayList<>();
        // The z/OS table listing selects NAME, TYPE, REMARKS.
        TestSupport.setPrivateConnection(agent, sequentialPreparedConnection(captured,
            rows(
                row("NAME", "ITEM", "TYPE", "T", "REMARKS", ""),
                row("NAME", "ITEM_VW", "TYPE", "V", "REMARKS", ""),
                row("NAME", "ORDER_", "TYPE", "T", "REMARKS", ""))));

        List<TableInfo> tables = agent.listTables("CNITEM",
            new MetadataListConstraints("ITEM", 10, null, List.of("TABLE")));

        assertEquals(1, tables.size());
        assertEquals("ITEM", tables.get(0).getName());
        assertTrue(captured.stream().noneMatch(sql -> sql.contains("SYSCAT")),
            "the z/OS listing must never reach SYSCAT: " + captured);
    }

    @Test
    void zosForeignKeysResolveTheReferencedColumnFromThePrimaryIndex() {
        Db2Agent agent = new Db2Agent();
        zosCatalog(agent);
        List<String> captured = new ArrayList<>();
        TestSupport.setPrivateConnection(agent, sequentialPreparedConnection(captured,
            rows(
                row("RELNAME", "DEPT¥NBR", "REFTBNAME", "SUBCLASS_FINELINE",
                    "FK_COL", "DEPT_NBR", "REF_COL", "DEPT_NBR"),
                row("RELNAME", "DEPT¥NBR", "REFTBNAME", "SUBCLASS_FINELINE",
                    "FK_COL", "SUBCLASS_NBR", "REF_COL", "SUBCLASS_NBR"),
                // The referenced table has no primary constraint in the catalog, so
                // the referenced column stays empty instead of dropping the row.
                row("RELNAME", "VNPK¥WEI", "REFTBNAME", "VNPK_WEIGHT_FORMAT",
                    "FK_COL", "VNPK_WEIGHT_FMT_CD", "REF_COL", ""))));

        List<ForeignKeyInfo> keys = agent.listForeignKeys("CNITEM", "ITEM");

        assertEquals(3, keys.size());
        assertEquals("SUBCLASS_FINELINE", keys.get(0).getRef_table());
        assertEquals("DEPT_NBR", keys.get(0).getRef_column());
        assertEquals("SUBCLASS_NBR", keys.get(1).getRef_column());
        assertEquals("VNPK_WEIGHT_FORMAT", keys.get(2).getRef_table());
        assertEquals("", keys.get(2).getRef_column());
    }

    @Test
    void zosForeignKeyLookupUsesThePrimaryIndexNotSysRelIxname() {
        Db2Agent agent = new Db2Agent();
        zosCatalog(agent);
        List<String> captured = new ArrayList<>();
        TestSupport.setPrivateConnection(agent, sequentialPreparedConnection(captured, rows()));

        agent.listForeignKeys("CNITEM", "ITEM");

        String sql = captured.get(0);
        // 8856 of 8859 SYSRELS rows on this subsystem have a blank IXNAME, so the
        // referenced column has to come from the primary index of the referenced table.
        assertTrue(sql.contains("UNIQUERULE = 'P'"), sql);
        assertTrue(sql.contains("K.COLSEQ = F.COLSEQ"), sql);
        assertFalse(sql.contains("R.IXNAME"), sql);
        // One table name has a primary index in many schemas; without the collapse the
        // join multiplies rows.
        assertTrue(sql.contains("GROUP BY TBNAME"), sql);
        // A single round trip: the previous version issued one query per relationship.
        assertEquals(1, captured.size());
    }

    @Test
    void zosCharacterDefaultsAreQuotedButNumericDefaultsAreNot() {
        Db2Agent agent = new Db2Agent();
        zosCatalog(agent);
        List<String> captured = new ArrayList<>();
        TestSupport.setPrivateConnection(agent, sequentialPreparedConnection(captured,
            rows(),
            rows(
                row("NAME", "MASTER_CARTON_IND", "TYPENAME", "CHAR", "NULLS", "N", "DEFAULT", "N",
                    "LENGTH", 1, "SCALE", 0, "REMARKS", ""),
                row("NAME", "SEGREGATION_CODE", "TYPENAME", "SMALLINT", "NULLS", "N", "DEFAULT", "1",
                    "LENGTH", 2, "SCALE", 0, "REMARKS", ""),
                row("NAME", "ITEM_NBR", "TYPENAME", "INTEGER", "NULLS", "N", "DEFAULT", "",
                    "LENGTH", 4, "SCALE", 0, "REMARKS", ""))));

        List<ColumnInfo> columns = agent.getColumns("CNITEM", "ITEM");

        // Bare "N" would produce DEFAULT N in DDL, which z/OS rejects with -104.
        assertEquals("'N'", columns.get(0).getColumn_default());
        assertEquals("1", columns.get(1).getColumn_default());
        assertNull(columns.get(2).getColumn_default());
    }

    @Test
    void zosDefaultsDoubleEmbeddedQuotes() {
        Db2Agent agent = new Db2Agent();
        zosCatalog(agent);
        List<String> captured = new ArrayList<>();
        TestSupport.setPrivateConnection(agent, sequentialPreparedConnection(captured,
            rows(),
            rows(row("NAME", "QUOTED", "TYPENAME", "VARCHAR", "NULLS", "Y", "DEFAULT", "it's",
                     "LENGTH", 20, "SCALE", 0, "REMARKS", ""))));

        List<ColumnInfo> columns = agent.getColumns("CNITEM", "T");

        assertEquals("'it''s'", columns.get(0).getColumn_default());
    }

    @Test
    void disconnectClearsTheCatalogChoiceSoAPooledAgentDoesNotLeakIt() throws Exception {
        Db2Agent agent = new Db2Agent();
        zosCatalog(agent);

        invokeDisconnect(agent);

        assertFalse(readZosCatalog(agent), "a reused agent must not stay on the z/OS surface");
    }

    // --- helpers -----------------------------------------------------------

    private static void zosCatalog(Db2Agent agent) {
        try {
            Field field = Db2Agent.class.getDeclaredField("zosCatalog");
            field.setAccessible(true);
            field.set(agent, true);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException(e);
        }
    }

    private static boolean readZosCatalog(Db2Agent agent) throws Exception {
        Field field = Db2Agent.class.getDeclaredField("zosCatalog");
        field.setAccessible(true);
        return (boolean) field.get(agent);
    }

    private static void invokeDisconnect(Db2Agent agent) throws Exception {
        Method method = com.dbx.agent.AbstractJdbcAgent.class.getDeclaredMethod("afterDisconnect");
        method.setAccessible(true);
        method.invoke(agent);
    }

    private static Connection statementConnection(
        AtomicReference<String> lastSql,
        List<String> captured,
        ResultSet resultSet
    ) {
        Statement statement = proxy(Statement.class, (method, args) -> {
            if ("executeQuery".equals(method.getName())) {
                String sql = String.valueOf(args[0]);
                lastSql.set(sql);
                captured.add(sql);
                return resultSet;
            }
            if ("close".equals(method.getName())) {
                return null;
            }
            return defaultValue(method.getReturnType());
        });
        return proxy(Connection.class, (method, args) -> {
            if ("createStatement".equals(method.getName())) {
                return statement;
            }
            if ("isClosed".equals(method.getName())) {
                return false;
            }
            return defaultValue(method.getReturnType());
        });
    }

    /**
     * Each prepared statement consumes the next result set. The SQL a branch
     * chose is recorded per call, which is what these tests assert on.
     */
    private static Connection sequentialPreparedConnection(List<String> captured, ResultSet... resultSets) {
        int[] next = {0};
        return proxy(Connection.class, (method, args) -> {
            String name = method.getName();
            if ("prepareStatement".equals(name)) {
                String sql = String.valueOf(args[0]);
                captured.add(sql);
                int index = Math.min(next[0]++, resultSets.length - 1);
                ResultSet resultSet = resultSets[index];
                return proxy(PreparedStatement.class, (stmtMethod, stmtArgs) -> {
                    String m = stmtMethod.getName();
                    if ("setString".equals(m) || "setObject".equals(m) || "setInt".equals(m)) {
                        return null;
                    }
                    if ("executeQuery".equals(m)) {
                        return resultSet;
                    }
                    if ("close".equals(m)) {
                        return null;
                    }
                    return defaultValue(stmtMethod.getReturnType());
                });
            }
            if ("isClosed".equals(name)) {
                return false;
            }
            return defaultValue(method.getReturnType());
        });
    }

    @SafeVarargs
    private static ResultSet rows(Map<String, Object>... rows) {
        int[] index = {-1};
        return proxy(ResultSet.class, (method, args) -> {
            String name = method.getName();
            if ("next".equals(name)) {
                index[0] += 1;
                return index[0] < rows.length;
            }
            if ("getString".equals(name)) {
                Map<String, Object> current = rows[Math.max(index[0], 0)];
                if (args[0] instanceof Number) {
                    int column = ((Number) args[0]).intValue() - 1;
                    String key = current.keySet().stream().skip(column).findFirst().orElse(null);
                    Object value = current.get(key);
                    return value == null ? null : String.valueOf(value);
                }
                Object value = current.get(args[0]);
                return value == null ? null : String.valueOf(value);
            }
            if ("getObject".equals(name)) {
                Map<String, Object> current = rows[Math.max(index[0], 0)];
                if (args[0] instanceof Number) {
                    int column = ((Number) args[0]).intValue() - 1;
                    String key = current.keySet().stream().skip(column).findFirst().orElse(null);
                    return current.get(key);
                }
                return current.get(args[0]);
            }
            if ("close".equals(name)) {
                return null;
            }
            return defaultValue(method.getReturnType());
        });
    }

    private static Map<String, Object> row(Object... values) {
        Map<String, Object> row = new LinkedHashMap<>();
        for (int i = 0; i + 1 < values.length; i += 2) {
            row.put(String.valueOf(values[i]), values[i + 1]);
        }
        return row;
    }

    /** Single-column position-based row, for queries that select just one column. */
    private static Map<String, Object> value(Object single) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("COL_1", single);
        return row;
    }

    private interface MethodHandler {
        Object handle(Method method, Object[] args) throws Exception;
    }

    private static <T> T proxy(Class<T> type, MethodHandler handler) {
        InvocationHandler invocationHandler = (proxy, method, args) -> handler.handle(method, args);
        return type.cast(Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[] {type}, invocationHandler));
    }

    private static Object defaultValue(Class<?> type) {
        if (Boolean.TYPE.equals(type)) {
            return false;
        }
        if (Byte.TYPE.equals(type)) {
            return (byte) 0;
        }
        if (Short.TYPE.equals(type)) {
            return (short) 0;
        }
        if (Integer.TYPE.equals(type)) {
            return 0;
        }
        if (Long.TYPE.equals(type)) {
            return 0L;
        }
        if (Float.TYPE.equals(type)) {
            return 0f;
        }
        if (Double.TYPE.equals(type)) {
            return 0.0d;
        }
        if (Character.TYPE.equals(type)) {
            return '\0';
        }
        return null;
    }
}
