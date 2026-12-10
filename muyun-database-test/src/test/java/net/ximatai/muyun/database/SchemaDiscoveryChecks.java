package net.ximatai.muyun.database;

import net.ximatai.muyun.database.core.builder.Column;
import net.ximatai.muyun.database.core.builder.ColumnType;
import net.ximatai.muyun.database.core.builder.TableBase;
import net.ximatai.muyun.database.core.builder.TableWrapper;
import net.ximatai.muyun.database.core.orm.MigrationChange;
import net.ximatai.muyun.database.core.orm.MigrationOptions;
import net.ximatai.muyun.database.core.orm.SchemaManager;
import net.ximatai.muyun.database.jdbi.JdbiDatabaseOperations;
import net.ximatai.muyun.database.jdbi.JdbiMetaDataLoader;
import org.jdbi.v3.core.Jdbi;

import javax.sql.DataSource;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.ResultSet;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

final class SchemaDiscoveryChecks {
    private SchemaDiscoveryChecks() {}

    static void targetedDiscoveryDoesNotGrow(DataSource dataSource, JdbiDatabaseOperations<?> admin) {
        admin.execute("create table parent_probe_a (parent_code int)");
        admin.execute("create table child_probe_a (parent_code int, child_code int)");
        try {
            var probe = new DiscoveryProbe(dataSource);
            TableWrapper model = TableWrapper.withName("child_probe_a")
                    .setInherit(new TableBase(null, "parent_probe_a"))
                    .addColumn(Column.of("child_code").setType(ColumnType.INT));
            var before = probe.plan(model);

            // These tables would match the unescaped JDBC table pattern and
            // return additional, unrelated column rows even with one call.
            for (int i = 0; i < 24; i++) {
                admin.execute("create table child" + (char) ('a' + i) + "probeXa (noise int)");
            }

            var after = probe.plan(model);
            assertEquals(before, after);
            assertEquals(1, after.connections());
            assertFalse(after.jdbcCalls().stream().anyMatch(call -> call.equals("getTables") || call.equals("getSchemas")));
            assertEquals(3, after.columnRows(), after.toString());
            assertEquals(2, after.jdbcCalls().stream().filter("getColumns"::equals).count(), after.toString());
            assertFalse(after.sqlCalls().isEmpty());
        } finally {
            for (int i = 0; i < 24; i++) {
                admin.execute("drop table if exists child" + (char) ('a' + i) + "probeXa");
            }
            admin.execute("drop table child_probe_a");
            admin.execute("drop table parent_probe_a");
        }
    }

    static void oldCacheLoadCannotPublishAfterReset(DataSource dataSource, JdbiDatabaseOperations<?> admin)
            throws Exception {
        String table = "metadata_created_after_reset";
        String schema = admin.getDefaultSchemaName();
        var firstLoadFinished = new CountDownLatch(1);
        var allowOldClose = new CountDownLatch(1);
        var opens = new AtomicInteger();
        Jdbi instrumented = Jdbi.create(() -> {
            Connection connection = dataSource.getConnection();
            if (opens.incrementAndGet() != 1) {
                return connection;
            }
            return proxy(Connection.class, (method, args) -> {
                if ("close".equals(method.getName())) {
                    // All snapshot rows were read before Jdbi closes the
                    // Handle. Pause before returning the loaded snapshot.
                    firstLoadFinished.countDown();
                    assertTrue(allowOldClose.await(10, TimeUnit.SECONDS));
                }
                return invoke(connection, method, args);
            });
        });
        var loader = new JdbiMetaDataLoader(instrumented);
        try (var worker = Executors.newSingleThreadExecutor()) {
            var originallyLoading = worker.submit(loader::getDBInfo);
            try {
                assertTrue(firstLoadFinished.await(10, TimeUnit.SECONDS));
                admin.execute("create table " + table + " (id int)");
                loader.resetInfo();
            } finally {
                allowOldClose.countDown();
            }
            var actual = originallyLoading.get(15, TimeUnit.SECONDS);
            assertTrue(actual.getSchema(schema).containsTable(table));
            assertSame(actual, loader.getDBInfo());
            assertEquals(2, opens.get());
        } finally {
            admin.execute("drop table if exists " + table);
        }
    }

    private record MetadataWork(int connections, List<String> jdbcCalls, List<String> sqlCalls, int columnRows) {}

    private static final class DiscoveryProbe {
        private final Jdbi jdbi;
        private final List<String> jdbcCalls = new ArrayList<>();
        private final List<String> sqlCalls = new ArrayList<>();
        private int connections;
        private int columnRows;

        DiscoveryProbe(DataSource source) {
            jdbi = Jdbi.create(() -> {
                connections++;
                Connection connection = source.getConnection();
                return proxy(Connection.class, (method, args) -> {
                    if ("prepareStatement".equals(method.getName())) {
                        sqlCalls.add((String) args[0]);
                    } else if ("getMetaData".equals(method.getName())) {
                        return probeMetadata(connection.getMetaData());
                    }
                    return invoke(connection, method, args);
                });
            });
        }

        MetadataWork plan(TableWrapper model) {
            connections = 0;
            jdbcCalls.clear();
            sqlCalls.clear();
            columnRows = 0;
            var database = new JdbiDatabaseOperations<>(jdbi, new JdbiMetaDataLoader(jdbi), Long.class, "id");
            assertTrue(new SchemaManager(database).ensureTable(model, MigrationOptions.dryRun()).getChanges().stream()
                    .noneMatch(change -> change.getType()
                            == MigrationChange.Type.CREATE_TABLE));
            return new MetadataWork(connections, List.copyOf(jdbcCalls), List.copyOf(sqlCalls), columnRows);
        }

        private DatabaseMetaData probeMetadata(DatabaseMetaData metadata) {
            return proxy(DatabaseMetaData.class, (method, args) -> {
                jdbcCalls.add(method.getName());
                Object result = invoke(metadata, method, args);
                if ("getColumns".equals(method.getName())) {
                    return proxy(ResultSet.class, (rowMethod, rowArgs) -> {
                        Object value = invoke(result, rowMethod, rowArgs);
                        if ("next".equals(rowMethod.getName()) && Boolean.TRUE.equals(value)) {
                            columnRows++;
                        }
                        return value;
                    });
                }
                return result;
            });
        }
    }

    @FunctionalInterface
    private interface JdbcInvocation {
        Object call(Method method, Object[] args) throws Throwable;
    }

    private static <T> T proxy(Class<T> type, JdbcInvocation invocation) {
        return type.cast(Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[] {type},
                (proxy, method, args) -> invocation.call(method, args)));
    }

    private static Object invoke(Object target, Method method, Object[] args) throws Throwable {
        try {
            return method.invoke(target, args);
        } catch (InvocationTargetException e) {
            throw e.getCause();
        }
    }
}
