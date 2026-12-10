package net.ximatai.muyun.database;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import com.fasterxml.jackson.databind.ObjectMapper;
import net.ximatai.muyun.database.core.annotation.Default;
import net.ximatai.muyun.database.core.annotation.Id;
import net.ximatai.muyun.database.core.annotation.Table;
import net.ximatai.muyun.database.core.builder.Column;
import net.ximatai.muyun.database.core.builder.ColumnType;
import net.ximatai.muyun.database.core.builder.TableBuilder;
import net.ximatai.muyun.database.core.builder.TableWrapper;
import net.ximatai.muyun.database.core.exception.ConstraintViolation;
import net.ximatai.muyun.database.core.exception.ConstraintViolationClassifier;
import net.ximatai.muyun.database.core.exception.MuYunDatabaseException;
import net.ximatai.muyun.database.core.metadata.DBColumn;
import net.ximatai.muyun.database.core.metadata.DBIndex;
import net.ximatai.muyun.database.core.metadata.DBInfo;
import net.ximatai.muyun.database.core.metadata.DBTable;
import net.ximatai.muyun.database.core.orm.*;
import net.ximatai.muyun.database.jdbi.JdbiDatabaseOperations;
import net.ximatai.muyun.database.jdbi.JdbiMetaDataLoader;
import net.ximatai.muyun.database.jdbi.JdbiRecommendedPlugins;
import net.ximatai.muyun.database.jdbi.JdbiTransactionRunner;
import org.jdbi.v3.json.Json;
import org.jdbi.v3.core.Handle;
import org.jdbi.v3.core.Jdbi;
import org.jdbi.v3.core.mapper.CaseStrategy;
import org.jdbi.v3.core.mapper.MapMappers;
import org.jdbi.v3.sqlobject.customizer.Bind;
import org.jdbi.v3.sqlobject.customizer.Define;
import org.jdbi.v3.sqlobject.statement.GetGeneratedKeys;
import org.jdbi.v3.sqlobject.statement.SqlQuery;
import org.jdbi.v3.sqlobject.statement.SqlUpdate;
import org.jdbi.v3.core.statement.Slf4JSqlLogger;
import org.jdbi.v3.core.statement.UnableToExecuteStatementException;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.postgresql.util.PSQLException;
import org.testcontainers.containers.JdbcDatabaseContainer;

import javax.sql.DataSource;
import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.Date;
import java.sql.Timestamp;
import java.sql.SQLException;
import java.sql.SQLIntegrityConstraintViolationException;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
public abstract class MuYunDatabaseBaseTest {

    private DataSource dataSource;

    Jdbi jdbi;
    JdbiMetaDataLoader loader;
    JdbiDatabaseOperations<String> db;
    SimpleEntityManager orm;
    JdbiTransactionRunner<String> txRunner;

    abstract DatabaseType getDatabaseType();

    abstract Column getPrimaryKey();

    abstract JdbcDatabaseContainer getContainer();

    DataSource getDataSource() {
        if (dataSource == null) {
            HikariConfig config = new HikariConfig();
            config.setJdbcUrl(getContainer().getJdbcUrl());
            config.setUsername(getContainer().getUsername());
            config.setPassword(getContainer().getPassword());
            config.setDriverClassName(getContainer().getDriverClassName());
            dataSource = new HikariDataSource(config);
        }
        return dataSource;
    }

    @Test
    void targetedSchemaDiscoveryDoesNotGrowWithUnrelatedTables() {
        SchemaDiscoveryChecks.targetedDiscoveryDoesNotGrow(getDataSource(), db);
    }

    @Test
    void oldSharedMetadataLoadCannotPublishAfterReset() throws Exception {
        SchemaDiscoveryChecks.oldCacheLoadCannotPublishAfterReset(getDataSource(), db);
    }

    @BeforeAll
    void setUp() {
        jdbi = Jdbi.create(getDataSource())
                .setSqlLogger(new Slf4JSqlLogger());
        JdbiRecommendedPlugins.installCommon(jdbi);
        if (getDatabaseType() == DatabaseType.POSTGRESQL) {
            JdbiRecommendedPlugins.installPostgres(jdbi);
        }
        jdbi.getConfig(MapMappers.class).setCaseChange(CaseStrategy.NOP);
        loader = new JdbiMetaDataLoader(jdbi);
        db = new JdbiDatabaseOperations<>(jdbi, loader, String.class, "id");
        orm = new DefaultSimpleEntityManager(db);
        txRunner = new JdbiTransactionRunner<>(jdbi, loader, String.class, "id");
    }

    @BeforeEach
    void beforeEach() {
        // 每次测试前都对齐 basic 表基线结构，避免测试间顺序耦合
        ensureBasicTable();
    }

    @Test
    void classifiesDuplicateConstraintFromJdbiWrite() {
        db.execute("create table constraint_test_unique (code varchar(40), constraint uq_test_code unique (code))");
        db.execute("insert into constraint_test_unique values (?)", "private-duplicate-value");
        var failure = assertThrows(UnableToExecuteStatementException.class,
                () -> db.execute("insert into constraint_test_unique values (?)", "private-duplicate-value"));
        boolean postgres = getDatabaseType() == DatabaseType.POSTGRESQL;
        SQLException original = postgres ? assertInstanceOf(PSQLException.class, failure.getCause())
                : assertInstanceOf(SQLIntegrityConstraintViolationException.class, failure.getCause());
        assertEquals(postgres ? "23505" : "23000", original.getSQLState());
        if (!postgres) {
            assertEquals(1062, original.getErrorCode());
        }

        var violation = ConstraintViolationClassifier.classify(failure, db.getDBInfo().getDatabaseType()).orElseThrow();
        assertEquals(ConstraintViolation.Kind.UNIQUE, violation.kind());
        assertEquals(postgres ? Optional.of("uq_test_code") : Optional.empty(), violation.constraintName());
        assertTrue(violation.columnName().isEmpty());
        assertEquals("ConstraintViolation[kind=UNIQUE]", violation.toString());
        assertSame(original, failure.getCause());
    }

    @Test
    void classifiesNotNullConstraintFromJdbiWrite() {
        db.execute("create table constraint_test_not_null (required_code varchar(40) not null)");
        var failure = assertThrows(UnableToExecuteStatementException.class,
                () -> db.execute("insert into constraint_test_not_null values (null)"));
        boolean postgres = getDatabaseType() == DatabaseType.POSTGRESQL;
        SQLException original = postgres ? assertInstanceOf(PSQLException.class, failure.getCause())
                : assertInstanceOf(SQLIntegrityConstraintViolationException.class, failure.getCause());
        assertEquals(postgres ? "23502" : "23000", original.getSQLState());
        if (!postgres) {
            assertEquals(1048, original.getErrorCode());
        }

        var violation = ConstraintViolationClassifier.classify(failure, db.getDBInfo().getDatabaseType()).orElseThrow();
        assertEquals(ConstraintViolation.Kind.NOT_NULL, violation.kind());
        assertTrue(violation.constraintName().isEmpty());
        assertEquals(postgres ? Optional.of("required_code") : Optional.empty(), violation.columnName());
        assertSame(original, failure.getCause());
    }

    protected void testGetDBInfo() {
        DBInfo info = loader.getDBInfo();

        assertEquals(getDatabaseType().name().toLowerCase(), info.getTypeName().toLowerCase());
        assertNotNull(info.getDefaultSchema());
    }

    protected void ensureBasicTable() {
        TableWrapper basic = TableWrapper.withName("basic")
                .setPrimaryKey(getPrimaryKey())
                .setComment("测试表")
                .addColumn(Column.of("v_name").setLength(20).setIndexed().setComment("名称").setDefaultValue("test"))
                .addColumn(Column.of("i_age").setComment("年龄"))
                .addColumn(Column.of("n_price").setPrecision(10).setScale(2))
                .addColumn("b_flag")
                .addColumn("d_date")
                .addColumn(Column.of("t_create").setDefaultValueAny("CURRENT_TIMESTAMP"));

        new TableBuilder(db).build(basic);

    }

    protected void testTableBuilder() {
        ensureBasicTable();

        DBInfo info = loader.getDBInfo();
        DBTable table = info.getDefaultSchema().getTable("basic");
        assertNotNull(table);
        assertTrue(table.contains("id"));
        assertTrue(table.contains("v_name"));
        assertTrue(table.contains("b_flag"));
        assertTrue(table.contains("i_age"));
        assertTrue(table.getColumn("id").isPrimaryKey());
    }

    protected void testTableBuilderChangeLength() {
        String tableName = "test_table_builder_change_length";
        TableWrapper basic = TableWrapper.withName(tableName)
                .setPrimaryKey(getPrimaryKey())
                .setComment("测试表")
                .addColumn(Column.of("v_name").setLength(20).setIndexed().setComment("名称").setDefaultValue("test"))
                .addColumn(Column.of("i_age").setComment("年龄"))
                .addColumn(Column.of("n_price").setPrecision(10).setScale(2))
                .addColumn("b_flag")
                .addColumn("d_date")
                .addColumn(Column.of("t_create").setDefaultValueAny("CURRENT_TIMESTAMP"));

        new TableBuilder(db).build(basic);

        Map body = Map.of("v_name", "abcd_efgh",
                "i_age", 5,
                "b_flag", true,
                "n_price", 10.2,
                "d_date", "2024-01-01"
        );

        String id = db.insertItem(tableName, body);

        TableWrapper basic2 = TableWrapper.withName(tableName)
                .addColumn(Column.of("v_name").setLength(12).setIndexed().setComment("名称").setDefaultValue("test"));

        new TableBuilder(db).build(basic2);

        DBInfo info = loader.getDBInfo();

        DBTable table = info.getDefaultSchema().getTable(tableName);
        DBColumn vName = table.getColumn("v_name");

        assertEquals(12, vName.getLength());
    }

    protected void testTableBuilderWithoutDefaultSchema() {
        String schema = "test_schema_without_default";
        TableWrapper basic = TableWrapper.withName("basic")
                .setSchema(schema)
                .setPrimaryKey(getPrimaryKey())
                .setComment("测试表")
                .addColumn(Column.of("v_name").setLength(20).setIndexed().setComment("名称").setDefaultValue("test"))
                .addColumn(Column.of("i_age").setComment("年龄"))
                .addColumn(Column.of("n_price").setPrecision(10).setScale(2))
                .addColumn("b_flag")
                .addColumn("d_date")
                .addColumn(Column.of("t_create").setDefaultValueAny("CURRENT_TIMESTAMP"));

        new TableBuilder(db).build(basic);

        DBInfo info = loader.getDBInfo();

        DBTable table = info.getSchema(schema).getTable("basic");

        assertNotNull(table);

        assertTrue(table.contains("id"));
        assertTrue(table.contains("v_name"));
        assertTrue(table.contains("b_flag"));
        assertTrue(table.contains("i_age"));

        assertTrue(table.getColumn("id").isPrimaryKey());
    }

    protected void testTableAndColumnCommentsLoadedFromMetadata() {
        String tableName = "test_comment_metadata";
        TableWrapper table = TableWrapper.withName(tableName)
                .setPrimaryKey(getPrimaryKey())
                .setComment("Comment metadata table")
                .addColumn(Column.of("v_name")
                        .setLength(32)
                        .setComment("Display name")
                        .setDefaultValue("guest"));

        new TableBuilder(db).build(table);
        db.resetDBInfo();

        DBTable dbTable = loader.getDBInfo().getDefaultSchema().getTable(tableName);
        assertNotNull(dbTable);
        assertEquals("Comment metadata table", dbTable.getDescription());
        assertEquals("Display name", dbTable.getColumn("v_name").getDescription());

        MigrationResult dryRun = new SchemaManager(db).ensureTable(table, MigrationOptions.dryRunStrict());
        assertFalse(dryRun.isChanged());
    }

    protected void testSimpleInsert() {

        Instant now = Instant.parse("2026-05-28T03:00:00Z");
        Map body = Map.of("v_name", "test_name",
                "i_age", 5,
                "b_flag", true,
                "n_price", 10.2,
                "d_date", "2024-01-01",
                "t_create", now
        );

        String id = db.insertItem("basic", body);
        assertNotNull(id);

        Map<String, Object> item = db.getItem("basic", id);

        assertNotNull(item);
        assertEquals("test_name", item.get("v_name"));
        assertEquals(5, item.get("i_age"));
        assertEquals(true, item.get("b_flag"));
        assertEquals(0, BigDecimal.valueOf(10.2).compareTo((BigDecimal) item.get("n_price")));
        assertEquals(LocalDate.of(2024, 1, 1), ((Date) item.get("d_date")).toLocalDate());
        assertEquals(now, ((Timestamp) item.get("t_create")).toInstant());
    }

    protected void testUpsert() {

        Map body = Map.of(
                "v_name", "test_name",
                "i_age", 5,
                "b_flag", true,
                "n_price", 10.2,
                "d_date", "2024-01-01"
        );

        String id = db.insertItem("basic", body);
        assertNotNull(id);

        Map<String, Object> item = db.getItem("basic", id);

        assertNotNull(item);
        assertEquals("test_name", item.get("v_name"));
        assertEquals(5, item.get("i_age"));
        assertEquals(true, item.get("b_flag"));
        assertEquals(0, BigDecimal.valueOf(10.2).compareTo((BigDecimal) item.get("n_price")));
        assertEquals(LocalDate.of(2024, 1, 1), ((Date) item.get("d_date")).toLocalDate());

        Map body2 = Map.of(
                "id", id,
                "v_name", "test_name2",
                "i_age", 6,
                "b_flag", true
        );

        int upserted2 = db.upsertItem("basic", body2);
        assertEquals(1, upserted2);

        item = db.getItem("basic", id);

        assertNotNull(item);
        assertEquals("test_name2", item.get("v_name"));
        assertEquals(6, item.get("i_age"));
        assertEquals(true, item.get("b_flag"));
        assertEquals(0, BigDecimal.valueOf(10.2).compareTo((BigDecimal) item.get("n_price")));
        assertEquals(LocalDate.of(2024, 1, 1), ((Date) item.get("d_date")).toLocalDate());

    }

    protected void testAtomicUpsertConcurrent() throws InterruptedException {
        assertTrue(db.supportsAtomicUpsert(), "Current database should support atomic upsert");

        String tableName = "atomic_upsert_concurrent";
        TableWrapper table = TableWrapper.withName(tableName)
                .setPrimaryKey(getPrimaryKey())
                .addColumn(Column.of("v_name").setLength(64))
                .addColumn(Column.of("i_age"));
        new TableBuilder(db).build(table);

        String id = getDatabaseType() == DatabaseType.POSTGRESQL ? UUID.randomUUID().toString() : "1";
        int threads = 12;
        int iterations = 20;
        CountDownLatch startGate = new CountDownLatch(1);
        CountDownLatch doneGate = new CountDownLatch(threads);
        AtomicInteger failures = new AtomicInteger(0);
        AtomicReference<String> firstError = new AtomicReference<>();
        ExecutorService pool = Executors.newFixedThreadPool(threads);

        for (int i = 0; i < threads; i++) {
            final int worker = i;
            pool.submit(() -> {
                try {
                    startGate.await(5, TimeUnit.SECONDS);
                    for (int j = 0; j < iterations; j++) {
                        db.atomicUpsertItem(tableName, Map.of(
                                "id", id,
                                "v_name", "worker_" + worker,
                                "i_age", worker
                        ));
                    }
                } catch (Exception e) {
                    failures.incrementAndGet();
                    firstError.compareAndSet(null, e.getClass().getName() + ": " + e.getMessage());
                } finally {
                    doneGate.countDown();
                }
            });
        }

        startGate.countDown();
        assertTrue(doneGate.await(60, TimeUnit.SECONDS), "Concurrent upsert tasks timed out");
        pool.shutdownNow();

        assertEquals(0, failures.get(),
                "Atomic upsert should not fail under concurrent writes, first error: " + firstError.get());

        Map<String, Object> row = db.row("select count(*) as c from " + tableName + " where id = :id", Map.of("id", id));
        assertNotNull(row);
        Number count = (Number) row.get("c");
        assertEquals(1, count.intValue(), "Only one row should exist for the same primary key");
    }

    protected void testAtomicUpsertConcurrentHighContention() throws InterruptedException {
        assertTrue(db.supportsAtomicUpsert(), "Current database should support atomic upsert");

        String tableName = "atomic_upsert_high_contention";
        TableWrapper table = TableWrapper.withName(tableName)
                .setPrimaryKey(getPrimaryKey())
                .addColumn(Column.of("v_name").setLength(64))
                .addColumn(Column.of("i_age"));
        new TableBuilder(db).build(table);

        String id = getDatabaseType() == DatabaseType.POSTGRESQL ? UUID.randomUUID().toString() : "2";
        int threads = 24;
        int iterations = 40;
        CountDownLatch startGate = new CountDownLatch(1);
        CountDownLatch doneGate = new CountDownLatch(threads);
        AtomicInteger failures = new AtomicInteger(0);
        AtomicReference<String> firstError = new AtomicReference<>();
        ExecutorService pool = Executors.newFixedThreadPool(threads);

        for (int i = 0; i < threads; i++) {
            final int worker = i;
            pool.submit(() -> {
                try {
                    startGate.await(5, TimeUnit.SECONDS);
                    for (int j = 0; j < iterations; j++) {
                        db.atomicUpsertItem(tableName, Map.of(
                                "id", id,
                                "v_name", "hc_" + worker,
                                "i_age", worker
                        ));
                    }
                } catch (Exception e) {
                    failures.incrementAndGet();
                    firstError.compareAndSet(null, e.getClass().getName() + ": " + e.getMessage());
                } finally {
                    doneGate.countDown();
                }
            });
        }

        startGate.countDown();
        assertTrue(doneGate.await(90, TimeUnit.SECONDS), "High-contention upsert tasks timed out");
        pool.shutdownNow();

        assertEquals(0, failures.get(),
                "Atomic upsert should remain stable under high contention, first error: " + firstError.get());

        Map<String, Object> row = db.row("select count(*) as c from " + tableName + " where id = :id", Map.of("id", id));
        assertNotNull(row);
        Number count = (Number) row.get("c");
        assertEquals(1, count.intValue(), "Only one row should exist under high contention");
    }

    protected void testBatchInsert() {
        String schema = loader.getDBInfo().getDefaultSchemaName();
        Map<String, Object> body = Map.of("v_name", "test_name1",
                "i_age", 5,
                "b_flag", true,
                "n_price", 10.2,
                "d_date", "2024-01-01"
        );
        Map<String, Object> body2 = Map.of("v_name", "test_name2",
                "i_age", 5,
                "b_flag", true,
                "n_price", 10.2,
                "d_date", "2024-01-01"
        );

        List<String> ids = db.insertList("basic", List.of(body, body2));

        assertNotNull(ids);
        assertEquals(2, ids.size());
    }

    protected void testUpdate() {
        Map body = Map.of("v_name", "test_name",
                "i_age", 5,
                "b_flag", true,
                "n_price", 10.2,
                "d_date", "2024-01-01"
        );

        String id = db.insertItem("basic", body);
        assertNotNull(id);

        Map<String, Object> item = db.getItem("basic", id);

        assertEquals("test_name", item.get("v_name"));

        db.updateItem("basic", Map.of(
                "id", id,
                "v_name", "test_name2"));

        item = db.getItem("basic", id);

        assertEquals("test_name2", item.get("v_name"));
    }

    protected void testPatchUpdate() {
        Map<String, Object> body = Map.of(
                "v_name", "patch_source",
                "i_age", 5,
                "b_flag", true,
                "n_price", 10.2,
                "d_date", "2024-01-01"
        );

        String id = db.insertItem("basic", body);
        assertNotNull(id);

        int updated = db.patchUpdateItem("basic", id, Map.of("v_name", "patch_target"));
        assertEquals(1, updated);

        Map<String, Object> item = db.getItem("basic", id);
        assertEquals("patch_target", item.get("v_name"));
        assertEquals(5, ((Number) item.get("i_age")).intValue());

        int staleUpdate = db.patchUpdateItemWhere("basic",
                Map.of("v_name", "stale_update"),
                Map.of("id", id, "i_age", 999));
        assertEquals(0, staleUpdate);
        assertEquals("patch_target", db.getItem("basic", id).get("v_name"));

        int conditionalUpdate = db.patchUpdateItemWhere("basic",
                Map.of("v_name", "conditional_update"),
                Map.of("id", id, "i_age", 5));
        assertEquals(1, conditionalUpdate);
        assertEquals("conditional_update", db.getItem("basic", id).get("v_name"));

        int conditionalSameColumnUpdate = db.patchUpdateItemWhere("basic",
                Map.of("i_age", 6),
                Map.of("id", id, "i_age", 5));
        assertEquals(1, conditionalSameColumnUpdate);
        assertEquals(6, ((Number) db.getItem("basic", id).get("i_age")).intValue());

        int ignoredPkPatch = db.patchUpdateItemWhere("basic",
                Map.of("id", UUID.randomUUID().toString(), "v_name", "pk_patch_ignored"),
                Map.of("id", id));
        assertEquals(1, ignoredPkPatch);
        assertEquals("pk_patch_ignored", db.getItem("basic", id).get("v_name"));

        MuYunDatabaseException emptyWhere = assertThrows(
                MuYunDatabaseException.class,
                () -> db.patchUpdateItemWhere("basic", Map.of("v_name", "unsafe"), Map.of())
        );
        assertEquals("No where fields were provided for conditional patch update", emptyWhere.getMessage());

        MuYunDatabaseException nullWhere = assertThrows(
                MuYunDatabaseException.class,
                () -> db.patchUpdateItemWhere("basic", Map.of("v_name", "unsafe"), null)
        );
        assertEquals("No where fields were provided for conditional patch update", nullWhere.getMessage());

        MuYunDatabaseException unknownWhere = assertThrows(
                MuYunDatabaseException.class,
                () -> db.patchUpdateItemWhere("basic", Map.of("v_name", "unsafe"), Map.of("unknown_column", id))
        );
        assertEquals("No where fields were provided for conditional patch update", unknownWhere.getMessage());

        MuYunDatabaseException noEffectivePatch = assertThrows(
                MuYunDatabaseException.class,
                () -> db.patchUpdateItemWhere("basic", Map.of("id", id), Map.of("id", id))
        );
        assertEquals("No updatable fields were provided for patch update", noEffectivePatch.getMessage());

        MuYunDatabaseException nullPatch = assertThrows(
                MuYunDatabaseException.class,
                () -> db.patchUpdateItemWhere("basic", null, Map.of("id", id))
        );
        assertEquals("No updatable fields were provided for patch update", nullPatch.getMessage());

        MuYunDatabaseException ex = assertThrows(
                MuYunDatabaseException.class,
                () -> db.patchUpdateItem("basic", id, Map.of("id", id))
        );
        assertEquals("No updatable fields were provided for patch update", ex.getMessage());
    }

    protected void testDelete() {
        Map body = Map.of("v_name", "test_name",
                "i_age", 5,
                "b_flag", true,
                "n_price", 10.2,
                "d_date", "2024-01-01"
        );

        String id = db.insertItem("basic", body);
        assertNotNull(id);

        Integer deleteSize = db.deleteItem("basic", id);
        assertEquals(1, deleteSize);

        Map<String, Object> item = db.getItem("basic", id);

        assertNull(item);

        String conditionalId = db.insertItem("basic", body);
        assertNotNull(conditionalId);
        assertEquals(0, db.deleteItemWhere("basic", Map.of("id", conditionalId, "i_age", 999)));
        assertNotNull(db.getItem("basic", conditionalId));

        MuYunDatabaseException emptyWhere = assertThrows(
                MuYunDatabaseException.class,
                () -> db.deleteItemWhere("basic", Map.of())
        );
        assertEquals("No where fields were provided for conditional delete", emptyWhere.getMessage());

        MuYunDatabaseException nullWhere = assertThrows(
                MuYunDatabaseException.class,
                () -> db.deleteItemWhere("basic", null)
        );
        assertEquals("No where fields were provided for conditional delete", nullWhere.getMessage());

        MuYunDatabaseException unknownWhere = assertThrows(
                MuYunDatabaseException.class,
                () -> db.deleteItemWhere("basic", Map.of("unknown_column", conditionalId))
        );
        assertEquals("No where fields were provided for conditional delete", unknownWhere.getMessage());

        assertEquals(1, db.deleteItemWhere("basic", Map.of("id", conditionalId, "i_age", 5)));
        assertNull(db.getItem("basic", conditionalId));
    }

    protected void testRuntimeTableGateway() {
        RuntimeTableGateway gateway = new RuntimeTableGateway(
                db,
                db.getDefaultSchemaName(),
                "basic",
                RuntimeColumnMapper.of(Map.of(
                        "id", "id",
                        "name", "v_name",
                        "age", "i_age",
                        "b_flag", "b_flag"
                ))
        );
        String marker = "gw_" + UUID.randomUUID().toString().substring(0, 12);

        Object id = gateway.insert(Map.of(
                "name", marker,
                "age", 21,
                "b_flag", true
        ));
        assertNotNull(id);

        List<Map<String, Object>> queried = gateway.query(
                Criteria.of().eq("name", marker),
                PageRequest.of(1, 10),
                Sort.asc("age")
        );
        assertEquals(1, queried.size());
        assertEquals(marker, queried.getFirst().get("name"));

        List<Map<String, Object>> queriedColumns = gateway.queryColumns(
                Criteria.of().eq("name", marker),
                PageRequest.of(1, 10)
        );
        assertEquals(marker, queriedColumns.getFirst().get("v_name"));

        PageResult<Map<String, Object>> page = gateway.pageQuery(
                Criteria.of().eq("name", marker),
                PageRequest.of(1, 10)
        );
        assertEquals(1L, page.getTotal());

        assertEquals(1, gateway.patchWhere(
                Map.of("name", "gateway_patch"),
                Map.of("id", id, "age", 21)
        ));
        assertEquals("gateway_patch", db.getItem("basic", (String) id).get("v_name"));

        assertEquals(1, gateway.deleteWhere(Map.of("id", id)));
        assertNull(db.getItem("basic", (String) id));
    }

    protected void testRuntimeTableGatewayFieldProjectionAgainstDatabase() {
        String tableName = "runtime_projection_record";
        var table = TableWrapper.withName(tableName)
                .setPrimaryKey(getPrimaryKey())
                .addColumn(Column.of("v_marker").setType(ColumnType.VARCHAR).setLength(64))
                .addColumn(Column.of("i_rank").setType(ColumnType.INT))
                .addColumn(Column.of("v_label").setType(ColumnType.VARCHAR).setLength(64))
                .addColumn(Column.of("v_status").setType(ColumnType.VARCHAR).setLength(32))
                .addColumn(Column.of("csv_tags").setType(ColumnType.SET));
        new TableBuilder(db).build(table);
        var gateway = RuntimeTableGateway.of(db, TableMeta.builder(db.getDefaultSchemaName(), tableName)
                .id("id", "id", getDatabaseType() == DatabaseType.MYSQL ? ColumnType.BIGINT : ColumnType.VARCHAR, Object.class)
                .field("marker", "v_marker", ColumnType.VARCHAR, String.class)
                .field("rank", "i_rank", ColumnType.INT, Integer.class)
                .field("label", "v_label", ColumnType.VARCHAR, String.class)
                .field("status", "v_status", ColumnType.VARCHAR, CollectionStatus.class)
                .csvSet("tags", "csv_tags", Set.class, String.class)
                .build(), new CollectionStatusCodeConverter());
        String marker = UUID.randomUUID().toString();
        gateway.insert(Map.of("marker", marker, "rank", 20, "status", CollectionStatus.DISABLED));
        gateway.insert(Map.of("marker", marker, "rank", 10, "label", "First", "status", CollectionStatus.ENABLED,
                "tags", new LinkedHashSet<>(List.of("red", "blue"))));
        gateway.insert(Map.of("marker", marker, "rank", 30, "status", CollectionStatus.DISABLED, "tags", Set.of()));

        Criteria sameMarker = Criteria.of().eq("marker", marker);
        var projection = List.of("label", "status", "tags");
        var first = gateway.queryFields(projection, sameMarker,
                PageRequest.of(1, 1), Sort.asc("rank"));
        var second = gateway.queryFields(projection, sameMarker,
                PageRequest.of(2, 1), Sort.asc("rank"));
        var third = gateway.queryFields(projection, sameMarker,
                PageRequest.of(3, 1), Sort.asc("rank"));

        assertEquals(List.of(Map.of("label", "First", "status", CollectionStatus.ENABLED,
                "tags", Set.of("red", "blue"))), first);
        assertEquals(1, second.size());
        assertEquals(projection, List.copyOf(second.getFirst().keySet()));
        assertNull(second.getFirst().get("label"));
        assertEquals(CollectionStatus.DISABLED, second.getFirst().get("status"));
        assertNull(second.getFirst().get("tags"));
        assertEquals(1, third.size());
        assertEquals(Set.of(), third.getFirst().get("tags"));
        assertTrue(gateway.queryFields(List.of("label"), sameMarker, PageRequest.of(4, 1), Sort.asc("rank")).isEmpty());

        var legacy = gateway.query(sameMarker,
                PageRequest.of(2, 1), Sort.asc("rank"));
        assertEquals(Set.of(), legacy.getFirst().get("tags"));
    }

    protected void testRuntimeTableGatewayLikeIgnoreCaseAgainstDatabase() {
        RuntimeTableGateway gateway = new RuntimeTableGateway(
                db,
                db.getDefaultSchemaName(),
                "basic",
                RuntimeColumnMapper.of(Map.of(
                        "id", "id",
                        "name", "v_name",
                        "age", "i_age"
                ))
        );
        String marker = "Case" + UUID.randomUUID().toString().substring(0, 10);
        Object id = gateway.insert(Map.of(
                "name", marker,
                "age", 37
        ));

        try {
            String lowercasePattern = "%" + marker.toLowerCase(Locale.ROOT) + "%";
            assertEquals(1L, gateway.count(Criteria.of().likeIgnoreCase("name", lowercasePattern)));
            assertEquals(1L, gateway.count(
                    Criteria.of().eq("age", -1).orLikeIgnoreCase("name", lowercasePattern)
            ));
            assertEquals(0L, gateway.count(
                    Criteria.of().likeIgnoreCase("name", lowercasePattern + "_missing")
            ));
        } finally {
            gateway.deleteWhere(Map.of("id", id));
        }
    }

    protected void testRuntimeTableGatewayAggregateAgainstDatabase() {
        String tableName = "runtime_aggregate_record";
        TableWrapper table = TableWrapper.withName(tableName)
                .setPrimaryKey(getPrimaryKey())
                .addColumn(Column.of("v_marker").setType(ColumnType.VARCHAR).setLength(64))
                .addColumn(Column.of("v_category").setType(ColumnType.VARCHAR).setLength(64))
                .addColumn(Column.of("n_amount").setType(ColumnType.NUMERIC).setPrecision(10).setScale(2))
                .addColumn(Column.of("b_active").setType(ColumnType.BOOLEAN))
                .addColumn(Column.of("v_status").setType(ColumnType.VARCHAR).setLength(32))
                .addColumn(Column.of("d_day").setType(ColumnType.DATE))
                .addColumn(Column.of("t_happened_at").setType(ColumnType.TIMESTAMP));
        new TableBuilder(db).build(table);
        db.execute("delete from " + tableName);

        String marker = "aggregate_" + UUID.randomUUID().toString().substring(0, 12);
        RuntimeTableGateway gateway = new RuntimeTableGateway(
                db,
                TableMeta.builder(db.getDefaultSchemaName(), tableName)
                        .id("id", "id", getDatabaseType() == DatabaseType.MYSQL ? ColumnType.BIGINT : ColumnType.VARCHAR, Object.class)
                        .field("marker", "v_marker", ColumnType.VARCHAR, String.class)
                        .field("category", "v_category", ColumnType.VARCHAR, String.class)
                        .field("amount", "n_amount", ColumnType.NUMERIC, BigDecimal.class)
                        .field("active", "b_active", ColumnType.BOOLEAN, Boolean.class)
                        .field("status", "v_status", ColumnType.VARCHAR, CollectionStatus.class)
                        .field("day", "d_day", ColumnType.DATE, LocalDate.class)
                        .field("happenedAt", "t_happened_at", ColumnType.TIMESTAMP, LocalDateTime.class)
                        .build(),
                new CollectionStatusCodeConverter()
        );
        gateway.insert(Map.of("marker", marker, "category", "math", "amount", new BigDecimal("10.10"),
                "active", true, "status", CollectionStatus.ENABLED, "day", LocalDate.of(2026, 1, 1),
                "happenedAt", Timestamp.valueOf("2026-01-01 10:00:00")));
        gateway.insert(Map.of("marker", marker, "category", "math", "amount", new BigDecimal("23.00"),
                "active", true, "status", CollectionStatus.ENABLED, "day", LocalDate.of(2026, 1, 2),
                "happenedAt", Timestamp.valueOf("2026-01-02 10:00:00")));
        gateway.insert(Map.of("marker", marker, "category", "science", "amount", new BigDecimal("5.50"),
                "active", false, "status", CollectionStatus.DISABLED, "day", LocalDate.of(2026, 1, 3),
                "happenedAt", Timestamp.valueOf("2026-01-03 10:00:00")));

        AggregateResult result = gateway.aggregateResult(Criteria.of().eq("marker", marker), AggregateQuery.builder()
                .groupBy("category")
                .count("count")
                .sum("amount", "sum")
                .avg("amount", "avg")
                .min("amount", "min")
                .max("amount", "max")
                .build());

        assertEquals(2, result.rows().size());
        AggregateRow math = result.rows().stream()
                .filter(row -> "math".equals(row.value("category")))
                .findFirst().orElseThrow();
        assertEquals(2L, math.value("count"));
        assertEquals(0, new BigDecimal("33.10").compareTo((BigDecimal) math.value("sum")));
        assertEquals(0, new BigDecimal("16.55").compareTo((BigDecimal) math.value("avg")));
        assertEquals(0, new BigDecimal("10.10").compareTo((BigDecimal) math.value("min")));
        assertEquals(0, new BigDecimal("23.00").compareTo((BigDecimal) math.value("max")));

        AggregateResult typedGroups = gateway.aggregateResult(Criteria.of().eq("marker", marker), AggregateQuery.builder()
                .groupBy("active", "status")
                .count("count")
                .min("day", "firstDay")
                .max("happenedAt", "lastHappenedAt")
                .build());
        assertEquals(2, typedGroups.rows().size());
        assertTrue(typedGroups.rows().stream().allMatch(row -> row.value("active") instanceof Boolean));
        assertTrue(typedGroups.rows().stream().allMatch(row -> row.value("status") instanceof CollectionStatus));
        assertTrue(typedGroups.rows().stream().allMatch(row -> row.value("firstDay") instanceof LocalDate));
        assertTrue(typedGroups.rows().stream().allMatch(row -> row.value("lastHappenedAt") instanceof LocalDateTime));

        AggregateRow empty = gateway.aggregateResult(Criteria.of().eq("marker", "missing_" + marker), AggregateQuery.builder()
                .count("count")
                .sum("amount", "sum")
                .avg("amount", "avg")
                .min("day", "firstDay")
                .max("happenedAt", "lastHappenedAt")
                .build()).rows().getFirst();
        assertEquals(0L, empty.value("count"));
        assertNull(empty.value("sum"));
        assertNull(empty.value("avg"));
        assertNull(empty.value("firstDay"));
        assertNull(empty.value("lastHappenedAt"));
    }

    protected void testRuntimeTableGatewayCollectionCriteriaAgainstDatabase() {
        String tableName = "runtime_collection_record";
        TableWrapper table = TableWrapper.withName(tableName)
                .setPrimaryKey(getPrimaryKey())
                .addColumn(Column.of("v_marker").setType(ColumnType.VARCHAR).setLength(64))
                .addColumn(Column.of("csv_tags").setType(ColumnType.SET))
                .addColumn(Column.of("json_statuses").setType(ColumnType.JSON_SET));
        new TableBuilder(db).build(table);
        db.execute("delete from " + tableName);

        String marker = "runtime_collection_" + UUID.randomUUID().toString().substring(0, 12);
        RuntimeTableGateway gateway = new RuntimeTableGateway(
                db,
                TableMeta.builder(db.getDefaultSchemaName(), tableName)
                        .id("id", "id", getDatabaseType() == DatabaseType.MYSQL ? ColumnType.BIGINT : ColumnType.VARCHAR, Object.class)
                        .field("marker", "v_marker", ColumnType.VARCHAR, String.class)
                        .csvSet("csvTags", "csv_tags", Set.class, String.class)
                        .jsonSet("jsonStatuses", "json_statuses", Set.class, CollectionStatus.class)
                        .build(),
                new CollectionStatusCodeConverter()
        );

        assertFalse(gateway.exists(Criteria.of()));

        gateway.insert(Map.of(
                "marker", marker,
                "csvTags", new LinkedHashSet<>(List.of("red", "blue")),
                "jsonStatuses", new LinkedHashSet<>(List.of(CollectionStatus.ENABLED))
        ));
        gateway.insert(Map.of(
                "marker", marker,
                "csvTags", new LinkedHashSet<>(List.of("green")),
                "jsonStatuses", new LinkedHashSet<>(List.of(CollectionStatus.DISABLED))
        ));
        gateway.insert(Map.of(
                "marker", marker,
                "csvTags", new LinkedHashSet<>(),
                "jsonStatuses", new LinkedHashSet<>()
        ));

        assertTrue(gateway.exists(Criteria.of()));
        assertTrue(gateway.exists(Criteria.of().eq("marker", marker).contains("jsonStatuses", CollectionStatus.ENABLED)));
        assertTrue(gateway.exists(Criteria.of().eq("v_marker", marker).contains("json_statuses", CollectionStatus.DISABLED)));
        assertFalse(gateway.exists(Criteria.of().eq("marker", marker).contains("jsonStatuses", CollectionStatus.ENABLED)
                .contains("csvTags", "green")));

        assertEquals(1L, gateway.count(Criteria.of().eq("marker", marker).contains("csvTags", "red")));
        assertEquals(1L, gateway.count(Criteria.of().eq("marker", marker).containsAny(
                "csvTags",
                List.of("red", "yellow")
        )));
        assertEquals(1L, gateway.count(Criteria.of().eq("marker", marker).containsAny(
                "jsonStatuses",
                List.of(CollectionStatus.DISABLED)
        )));
        assertEquals(1L, gateway.count(Criteria.of().eq("marker", marker).containsAll(
                "csvTags",
                List.of("red", "blue")
        )));
        assertEquals(1L, gateway.count(Criteria.of().eq("marker", marker).isEmpty("csvTags")));
        assertEquals(1L, gateway.count(Criteria.of().eq("marker", marker).isEmpty("jsonStatuses")));

        assertEquals(1, gateway.patchWhere(
                Map.of("jsonStatuses", new LinkedHashSet<>(List.of(CollectionStatus.ENABLED, CollectionStatus.DISABLED))),
                Map.of("marker", marker, "csvTags", new LinkedHashSet<>(List.of("green")))
        ));
        assertEquals(1L, gateway.count(Criteria.of().eq("marker", marker).containsAll(
                "jsonStatuses",
                List.of(CollectionStatus.ENABLED, CollectionStatus.DISABLED)
        )));

        List<Map<String, Object>> decoded = gateway.list(
                Criteria.of().eq("marker", marker).contains("jsonStatuses", CollectionStatus.ENABLED),
                Sort.asc("marker")
        );
        assertEquals(2, decoded.size());
        assertTrue(decoded.stream().allMatch(row -> row.get("jsonStatuses") instanceof Set<?>));
        assertTrue(decoded.stream().anyMatch(row -> ((Set<?>) row.get("jsonStatuses")).contains(CollectionStatus.ENABLED)));

        List<Map<String, Object>> paged = gateway.query(
                Criteria.of().eq("marker", marker).containsAny("csvTags", List.of("red", "green")),
                PageRequest.of(1, 10)
        );
        assertEquals(2, paged.size());
        assertTrue(paged.stream().allMatch(row -> row.get("csvTags") instanceof Set<?>));

        List<Map<String, Object>> raw = gateway.listColumns(
                Criteria.of().eq("marker", marker).contains("jsonStatuses", CollectionStatus.ENABLED)
        );
        assertTrue(raw.stream().allMatch(row -> row.containsKey("json_statuses")));
        assertTrue(raw.stream().noneMatch(row -> row.containsKey("jsonStatuses")));
    }

    protected void testQuery() {
        Map body = Map.of("v_name", "test_name_x",
                "i_age", 5,
                "b_flag", true,
                "n_price", 10.2,
                "d_date", "2024-01-01"
        );

        String id = db.insertItem("basic", body);

        List<Map<String, Object>> queried = db.query("select * from basic where id = ?", List.of(id));

        assertEquals(1, queried.size());

        List<Map<String, Object>> queried2 = db.query("select * from basic where id = ?", id);

        assertEquals(1, queried2.size());

        List<Map<String, Object>> queried3 = db.query("select * from basic where id = :id", Map.of("id", id));

        assertEquals(1, queried3.size());

        Map<String, Object> row = db.row("select * from basic where id = :id", Map.of("id", id));

        assertEquals("test_name_x", queried.getFirst().get("v_name"));
        assertEquals("test_name_x", queried2.getFirst().get("v_name"));
        assertEquals("test_name_x", queried3.getFirst().get("v_name"));
        assertEquals("test_name_x", row.get("v_name"));

    }

    protected void testJdbiConnectionClosedWhenException() throws SQLException {
        AtomicReference<Connection> connection = new AtomicReference<>();
        assertThrowsExactly(SQLException.class, () -> {
            jdbi.withHandle(handle -> {
                connection.set(handle.getConnection());
                throw new SQLException("");
            });
        });

        assertTrue(connection.get().isClosed());
    }

    protected void testJdbiConnectionClosedWhenException2() throws SQLException {
        AtomicReference<Connection> connection = new AtomicReference<>();
        assertThrowsExactly(SQLException.class, () -> {
            try (Handle open = jdbi.open();) {
                connection.set(open.getConnection());
                throw new SQLException("");
            }
        });

        assertTrue(connection.get().isClosed());
    }

    protected void testJdbiConnectionClosedWhenException3() throws SQLException {
        AtomicReference<Connection> connection = new AtomicReference<>();
        assertThrowsExactly(SQLException.class, () -> {
            Handle open = jdbi.open();
            connection.set(open.getConnection());
            throw new SQLException("");
        });

        assertFalse(connection.get().isClosed());
    }

    protected void testModifyColumnTypeToText() {
        TableWrapper basic = TableWrapper.withName("test_modify_column_type_to_text")
                .setPrimaryKey(getPrimaryKey())
                .addColumn(Column.of("v_name")
                        .setLength(20)
                        .setComment("名称")
                        .setDefaultValue("test"));

        new TableBuilder(db).build(basic);

        Map body = Map.of("v_name", "abcd_efgh");

        String id = db.insertItem("test_modify_column_type_to_text", body);

        Map<String, Object> row = db.row("select * from test_modify_column_type_to_text where id = ?", id);

        assertEquals("abcd_efgh", row.get("v_name"));

        TableWrapper basicModify = TableWrapper.withName("test_modify_column_type_to_text")
                .setPrimaryKey(getPrimaryKey())
                .addColumn(Column.of("v_name")
                        .setType(ColumnType.TEXT)
                        .setComment("名称"));

        new TableBuilder(db).build(basicModify);

        Map<String, Object> row2 = db.row("select * from test_modify_column_type_to_text where id = ?", id);

        assertEquals("abcd_efgh", row2.get("v_name"));
    }

    protected void testInherit() {
        String schema = "test_inherit_direct_schema";
        String baseTable = "test_inherit_base_direct";
        String childTable = "test_inherit_child_direct";
        TableWrapper basic = TableWrapper.withName(baseTable)
                .setSchema(schema)
                .setPrimaryKey(getPrimaryKey())
                .addColumn(Column.of("v_name")
                        .setLength(20)
                        .setComment("名称")
                        .setDefaultValue("test"));

        new TableBuilder(db).build(basic);

        DBTable base = db.getDBInfo().getSchema(schema).getTable(baseTable);

        assertTrue(base.getColumn("id").isPrimaryKey());
        assertNotNull(base.getColumn("id").getDefaultValueWithString());

        TableWrapper child = TableWrapper.withName(childTable)
                .setSchema(schema)
                .addColumn(Column.of("v_name2")
                        .setLength(20)
                        .setComment("名称")
                        .setDefaultValue("test"))
                .setInherit(basic);

        new TableBuilder(db).build(child);

        DBInfo info = loader.getDBInfo();

        DBTable table = info.getSchema(schema).getTable(childTable);

        assertTrue(table.contains("id"));
        assertTrue(table.contains("v_name"));
        assertTrue(table.contains("v_name2"));
    }

    protected void testInheritLater() {
        String schema = "test_inherit_later_schema";
        String baseTable = "test_inherit_base_later";
        String childTable = "test_inherit_child_later";
        TableWrapper basic = TableWrapper.withName(baseTable)
                .setSchema(schema)
                .setPrimaryKey(getPrimaryKey())
                .addColumn(Column.of("v_name")
                        .setLength(20)
                        .setComment("名称")
                        .setDefaultValue("test"));

        new TableBuilder(db).build(basic);

        TableWrapper child = TableWrapper.withName(childTable)
                .setSchema(schema)
                .addColumn(Column.of("v_name2")
                        .setLength(20)
                        .setComment("名称")
                        .setDefaultValue("test"));

        new TableBuilder(db).build(child);

        child.setInherit(basic);

        new TableBuilder(db).build(child);

        DBInfo info = loader.getDBInfo();

        DBTable table = info.getSchema(schema).getTable(childTable);

        assertTrue(table.contains("id"));
        assertTrue(table.contains("v_name"));
        assertTrue(table.contains("v_name2"));
    }

    protected void testInheritMultiParentsForPostgres() {
        if (getDatabaseType() != DatabaseType.POSTGRESQL) {
            return;
        }

        String schema = "test_inherit_multi_schema";
        TableWrapper parent1 = TableWrapper.withName("test_inherit_parent1")
                .setSchema(schema)
                .addColumn(Column.of("v_name1").setLength(20).setDefaultValue("p1"));
        TableWrapper parent2 = TableWrapper.withName("test_inherit_parent2")
                .setSchema(schema)
                .addColumn(Column.of("v_name2").setLength(20).setDefaultValue("p2"));

        new TableBuilder(db).build(parent1);
        new TableBuilder(db).build(parent2);

        TableWrapper child = TableWrapper.withName("test_inherit_child_multi")
                .setSchema(schema)
                .addColumn(Column.of("v_child").setLength(20).setDefaultValue("c"))
                .setInherits(List.of(parent1, parent2));

        new TableBuilder(db).build(child);

        DBTable table = loader.getDBInfo().getSchema(schema).getTable("test_inherit_child_multi");
        assertTrue(table.contains("v_name1"));
        assertTrue(table.contains("v_name2"));
        assertTrue(table.contains("v_child"));

        List<Map<String, Object>> rows = db.query(
                "SELECT inhparent::regclass::text AS parent FROM pg_inherits WHERE inhrelid = ?::regclass",
                schema + ".test_inherit_child_multi"
        );
        assertEquals(2, rows.size());
    }

    protected void testTableBuilderWithEntity() {

        new TableBuilder(db).build(getEntityClass());

        DBInfo info = loader.getDBInfo();

        DBTable table = info.getDefaultSchema().getTable("test_entity");

        assertNotNull(table);

        assertTrue(table.contains("id"));
        assertTrue(table.contains("ID"));
        assertTrue(table.contains("Id"));
        assertTrue(table.contains("name"));
        assertTrue(table.contains("age"));
        assertTrue(table.contains("price"));
        assertTrue(table.contains("unique_token"));

        assertTrue(table.getColumn("id").isPrimaryKey());

        assertEquals(12, table.getColumn("age").getDefaultValue());
        assertEquals(true, table.getColumn("flag").getDefaultValue());
        assertEquals(new BigDecimal("1.23"), table.getColumn("price").getDefaultValue());
        assertEquals("CURRENT_TIMESTAMP", table.getColumn("create_time").getDefaultValue());

        System.out.println(table.getColumn("id").getDefaultValueWithString());

        List<DBIndex> indexList = table.getIndexList();
        assertTrue(indexList.stream()
                .anyMatch(i -> i.getColumns().containsAll(Arrays.asList("name", "age")) && i.isUnique())
        );

        assertTrue(indexList.stream()
                .anyMatch(i -> i.getColumns().containsAll(Arrays.asList("name", "flag")) && !i.isUnique())
        );

        assertTrue(indexList.stream()
                .anyMatch(i -> i.getColumns().size() == 1 && i.getColumns().contains("flag") && !i.isUnique())
        );

        assertTrue(indexList.stream()
                .anyMatch(i -> "uk_test_entity_code".equals(i.getName())
                        && i.getColumns().size() == 1
                        && i.getColumns().contains("code")
                        && i.isUnique())
        );

        assertTrue(indexList.stream()
                .anyMatch(i -> i.getColumns().size() == 1
                        && i.getColumns().contains("unique_token")
                        && i.isUnique())
        );

        String id = db.insertItem("test_entity", Map.of("code", 10));

        assertNotNull(id);

        Map<String, Object> row = db.row("select * from test_entity where id = ?", id);

        assertNotNull(row);

        assertEquals(10, row.get("code"));
        assertEquals(12, row.get("age"));
        assertEquals(new BigDecimal("1.23"), row.get("price"));
        assertEquals(true, row.get("flag"));
        assertNotNull(row.get("create_time"));

    }

    protected void testTableBuilderWithEntityNoIdDefaultValue() {
        new TableBuilder(db).build(TestEntityBaseNoIdDefaultValue.class);

        DBInfo info = loader.getDBInfo();

        DBTable table = info.getDefaultSchema().getTable("test_entity2");

        assertNotNull(table);

        assertTrue(table.contains("id"));
        assertTrue(table.getColumn("id").isPrimaryKey());
        assertFalse(table.getColumn("name2").isNullable());

        String string = db.insertItem("test_entity2",
                Map.of("id", UUID.randomUUID().toString(),
                        "name2", "test"));

        assertNotNull(string);
    }

    protected void testIndexChange() {
        String schema = "test_index_change_schema";
        String baseTable = "test_index_change_table";
        TableWrapper basic = TableWrapper.withName(baseTable)
                .setSchema(schema)
                .setPrimaryKey(getPrimaryKey())
                .addColumn(Column.of("v_name")
                        .setLength(20)
                        .setComment("名称")
                        .setDefaultValue("test"));

        new TableBuilder(db).build(basic);

        DBTable table = db.getDBInfo().getSchema(schema).getTable(baseTable);

        assertTrue(table.getColumn("id").isPrimaryKey());
        assertEquals(0, table.getIndexList().size());

        basic.addIndex("v_name");

        new TableBuilder(db).build(basic);

        table = db.getDBInfo().getSchema(schema).getTable(baseTable);

        assertEquals(1, table.getIndexList().size());
        assertFalse(table.getIndexList().getFirst().isUnique());

        basic.getIndexes().clear();

        // Auto-generated unique and ordinary names represent distinct indexes.
        // Replacing the old object requires selecting its actual name explicitly.
        basic.dropIndexByName(table.getIndexList().getFirst().getName());
        basic.addIndex("v_name", true);

        new TableBuilder(db).build(basic);

        table = db.getDBInfo().getSchema(schema).getTable(baseTable);

        assertEquals(1, table.getIndexList().size());
        assertTrue(table.getIndexList().getFirst().isUnique());

    }

    protected void testSpecialTableNameSupport() {
        String tableName = "测试-Order_表-01";
        String nameColumn = "姓名-Name";
        String ageColumn = "年龄_Age";
        TableWrapper specialTable = TableWrapper.withName(tableName)
                .setPrimaryKey(getPrimaryKey())
                .addColumn(Column.of(nameColumn).setType(ColumnType.VARCHAR).setLength(20))
                .addColumn(Column.of(ageColumn).setType(ColumnType.INT));

        new TableBuilder(db).build(specialTable);

        String id = db.insertItem(tableName, Map.of(nameColumn, "special_name", ageColumn, 7));
        assertNotNull(id);

        Map<String, Object> row = db.getItem(tableName, id);
        assertNotNull(row);
        assertEquals("special_name", row.get(nameColumn));
        assertEquals(7, row.get(ageColumn));

        int updated = db.patchUpdateItem(tableName, id, Map.of(nameColumn, "special_name_v2"));
        assertEquals(1, updated);
        Map<String, Object> patched = db.getItem(tableName, id);
        assertNotNull(patched);
        assertEquals("special_name_v2", patched.get(nameColumn));

        orm.ensureTable(OrmSpecialTableEntity.class);
        OrmSpecialTableEntity entity = new OrmSpecialTableEntity();
        entity.id = UUID.randomUUID().toString();
        entity.name = "orm_special";
        entity.age = 9;

        Object ormId = orm.insert(entity);
        assertNotNull(ormId);

        OrmSpecialTableEntity loaded = orm.findById(OrmSpecialTableEntity.class, ormId);
        assertNotNull(loaded);
        assertEquals("orm_special", loaded.name);
        assertEquals(9, loaded.age);

        List<OrmSpecialTableEntity> rows = orm.query(
                OrmSpecialTableEntity.class,
                Criteria.of().eq("name", "orm_special"),
                PageRequest.of(1, 10),
                Sort.desc("age")
        );
        assertFalse(rows.isEmpty());
        assertEquals("orm_special", rows.getFirst().name);
    }

    abstract Class<?> getEntityClass();
}

@Table(name = "test_entity2")
class TestEntityBaseNoIdDefaultValue {

    @Id
    @net.ximatai.muyun.database.core.annotation.Column(length = 36)
    public String id;

    @net.ximatai.muyun.database.core.annotation.Column(length = 20, comment = "名称", defaultVal = @Default(varchar = "test_name"), nullable = false)
    public String name;

    @net.ximatai.muyun.database.core.annotation.Column(length = 20, comment = "名称2", nullable = false)
    public String name2;

}

@Table(name = "orm_patch_entity")
class OrmPatchEntity {
    @Id
    @net.ximatai.muyun.database.core.annotation.Column(length = 64)
    public String id;

    @net.ximatai.muyun.database.core.annotation.Column(name = "v_name", length = 32)
    public String name;

    @net.ximatai.muyun.database.core.annotation.Column(name = "i_age")
    public Integer age;
}

@Table(name = "orm_instant_entity")
class OrmInstantEntity {
    @Id
    @net.ximatai.muyun.database.core.annotation.Column(length = 64)
    public String id;

    @net.ximatai.muyun.database.core.annotation.Column(name = "t_created_at")
    public java.time.Instant createdAt;
}

@Table(name = "orm_custom_id_entity")
class OrmCustomIdEntity {
    @Id(name = "biz_id")
    @net.ximatai.muyun.database.core.annotation.Column(length = 64)
    public String bizId;

    @net.ximatai.muyun.database.core.annotation.Column(name = "v_name", length = 32)
    public String name;

    @net.ximatai.muyun.database.core.annotation.Column(name = "i_age")
    public Integer age;
}

@Table(name = "orm_dryrun_entity")
class OrmDryRunEntity {
    @Id
    @net.ximatai.muyun.database.core.annotation.Column(length = 64)
    public String id;

    @net.ximatai.muyun.database.core.annotation.Column(name = "v_name", length = 20)
    public String name;
}

@Table(name = "orm_strict_entity")
class OrmStrictEntityV1 {
    @Id
    @net.ximatai.muyun.database.core.annotation.Column(length = 64)
    public String id;

    @net.ximatai.muyun.database.core.annotation.Column(name = "v_name", length = 20)
    public String name;
}

@Table(name = "orm_strict_entity")
class OrmStrictEntityV2 {
    @Id
    @net.ximatai.muyun.database.core.annotation.Column(length = 64)
    public String id;

    @net.ximatai.muyun.database.core.annotation.Column(name = "v_name", length = 128)
    public String name;
}

@Table(name = "orm_json_entity")
class OrmJsonEntity {
    @Id
    @net.ximatai.muyun.database.core.annotation.Column(length = 64)
    public String id;

    @net.ximatai.muyun.database.core.annotation.Column(name = "j_payload", type = net.ximatai.muyun.database.core.builder.ColumnType.JSON)
    public String payload;
}

@Table(name = "orm-特殊表")
class OrmSpecialTableEntity {
    @Id
    @net.ximatai.muyun.database.core.annotation.Column(length = 64)
    public String id;

    @net.ximatai.muyun.database.core.annotation.Column(name = "姓名-Name", length = 20)
    public String name;

    @net.ximatai.muyun.database.core.annotation.Column(name = "年龄_Age")
    public Integer age;
}

@Table(name = "orm_collection_query_entity")
class OrmCollectionQueryEntity {
    @Id
    @net.ximatai.muyun.database.core.annotation.Column(length = 64)
    public String id;

    @net.ximatai.muyun.database.core.annotation.Column(name = "v_marker", length = 32)
    public String marker;

    @net.ximatai.muyun.database.core.annotation.Column(name = "v_name", length = 32)
    public String name;

    @net.ximatai.muyun.database.core.annotation.Column(
            name = "csv_tags",
            type = net.ximatai.muyun.database.core.builder.ColumnType.SET
    )
    public java.util.Set<String> csvTags;

    @net.ximatai.muyun.database.core.annotation.Column(
            name = "json_tags",
            type = net.ximatai.muyun.database.core.builder.ColumnType.JSON_SET
    )
    public java.util.Set<String> jsonTags;

    @net.ximatai.muyun.database.core.annotation.Column(
            name = "statuses",
            type = net.ximatai.muyun.database.core.builder.ColumnType.JSON_SET
    )
    public java.util.Set<CollectionStatus> statuses;
}

enum CollectionStatus {
    ENABLED("enabled"),
    DISABLED("disabled");

    private final String code;

    CollectionStatus(String code) {
        this.code = code;
    }

    String code() {
        return code;
    }

    static CollectionStatus fromCode(Object value) {
        String text = String.valueOf(value);
        for (CollectionStatus status : values()) {
            if (status.code.equals(text)) {
                return status;
            }
        }
        throw new IllegalArgumentException("Unknown collection status code: " + text);
    }
}

class CollectionStatusCodeConverter implements DatabaseValueConverter {
    @Override
    public Object toDatabaseValue(Object value) {
        if (value instanceof CollectionStatus status) {
            return status.code();
        }
        return DatabaseValueConverter.DEFAULT.toDatabaseValue(value);
    }

    @Override
    public Object fromDatabaseValue(Object value, Class<?> targetType) {
        if (targetType == CollectionStatus.class) {
            return CollectionStatus.fromCode(value);
        }
        return DatabaseValueConverter.DEFAULT.fromDatabaseValue(value, targetType);
    }
}

interface SqlObjectBasicDao {

    @SqlUpdate("insert into <table>(v_name, i_age) values(:name, :age)")
    @GetGeneratedKeys("id")
    String insert(
            @Define("table") String table,
            @Bind("name") String name,
            @Bind("age") int age
    );

    @SqlQuery("select v_name from <table> where id = :id")
    String findNameById(@Define("table") String table, @Bind("id") String id);

    @SqlQuery("select count(*) from <table> where v_name = :name")
    int countByName(@Define("table") String table, @Bind("name") String name);
}

interface SqlObjectJsonDao {
    @SqlUpdate("insert into orm_json_entity(id, j_payload) values(:id, :payload)")
    void insert(@Bind("id") String id, @Json @Bind("payload") Map<String, Object> payload);

    @SqlQuery("select j_payload from orm_json_entity where id = :id")
    String findPayloadText(@Bind("id") String id);
}
