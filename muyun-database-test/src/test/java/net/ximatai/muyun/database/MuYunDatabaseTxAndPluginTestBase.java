package net.ximatai.muyun.database;

import net.ximatai.muyun.database.core.annotation.Id;
import net.ximatai.muyun.database.core.annotation.Table;
import net.ximatai.muyun.database.core.orm.BatchWriteException;
import net.ximatai.muyun.database.core.orm.BatchWriteResult;
import net.ximatai.muyun.database.core.orm.DefaultCrudRepository;
import net.ximatai.muyun.database.core.orm.RuntimeTableGateway;
import net.ximatai.muyun.database.jdbi.repository.RepositoryProxyFactory;
import org.jdbi.v3.core.Handle;
import org.jdbi.v3.core.statement.SqlLogger;
import org.jdbi.v3.core.statement.SqlStatements;
import org.jdbi.v3.core.statement.StatementContext;
import org.jdbi.v3.sqlobject.customizer.Bind;
import org.jdbi.v3.sqlobject.statement.BatchChunkSize;
import org.jdbi.v3.sqlobject.statement.SqlBatch;

import com.fasterxml.jackson.databind.ObjectMapper;
import net.ximatai.muyun.database.core.builder.Column;
import net.ximatai.muyun.database.core.builder.TableBuilder;
import net.ximatai.muyun.database.core.builder.TableWrapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInfo;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

public abstract class MuYunDatabaseTxAndPluginTestBase extends MuYunDatabaseOrmTestBase {

    private void ensureSqlObjectBasicTable(String tableName) {
        TableWrapper table = TableWrapper.withName(tableName)
                .setPrimaryKey(getPrimaryKey())
                .addColumn(Column.of("v_name").setLength(64))
                .addColumn(Column.of("i_age"));
        new TableBuilder(db).build(table);
    }

    private String sqlObjectTableName(String methodName) {
        return "sql_object_basic_" + Math.abs(methodName.hashCode());
    }

    @Test
    void writesMappedBatchesInInputOrderWithoutExistenceQueries() {
        createBatchTable();
        var repository = new DefaultCrudRepository<BatchEntity, Long>(BatchEntity.class, orm);
        var generatedOnly = new BatchEntity(null, "generated");
        var generatedAlso = new BatchEntity(null, "also generated");
        var explicit = new BatchEntity(100L, "explicit");
        var defaultOnly = new BatchEntity(null, null);
        var inserted = repository.insertBatch(List.of(generatedOnly, generatedAlso, explicit, defaultOnly), 2);
        assertEquals(4, inserted.totalAffectedRows().orElseThrow());
        assertEquals("generated", repository.findById(inserted.rows().get(0).id()).label);
        assertEquals("also generated", repository.findById(inserted.rows().get(1).id()).label);
        assertEquals(100L, inserted.rows().get(2).id());
        assertNull(generatedOnly.id, "batch insert keeps the input reusable after a rollback");
        assertEquals("default label", repository.findById(inserted.rows().get(3).id()).label);

        var runtime = new RuntimeTableGateway(db, null, "write_batch_probe", field -> field);
        Object runtimeId = runtime.insertBatch(List.of(Map.of("label", "generated at runtime")), 2).rows().getFirst().id();
        assertEquals("generated at runtime", repository.findById(((Number) runtimeId).longValue()).label);
        var changed = runtime.updateByIdBatch(List.of(
                Map.of("id", 100L, "label", "updated"),
                Map.of("id", 200L, "label", "missing")), 1);
        assertEquals(List.of(1, 0), changed.rows().stream().map(BatchWriteResult.Row::affectedRows).toList());
        assertEquals("updated", repository.findById(100L).label);

        var statements = new ArrayList<String>();
        SqlLogger before = jdbi.getConfig(SqlStatements.class).getSqlLogger();
        jdbi.setSqlLogger(new SqlLogger() {
            @Override
            public void logAfterExecution(StatementContext context) {
                statements.add(context.getParsedSql().getSql());
            }
        });
        try {
            var result = repository.upsertBatch(List.of(
                    new BatchEntity(100L, "upserted"),
                    new BatchEntity(300L, "new"),
                    new BatchEntity(301L, "also new"),
                    new BatchEntity(302L, "last")), 3);
            assertEquals(List.of(100L, 300L, 301L, 302L),
                    result.rows().stream().map(BatchWriteResult.Row::id).toList());
        } finally {
            jdbi.setSqlLogger(before);
        }
        assertEquals(2, statements.size(), statements.toString());
        assertTrue(statements.stream().allMatch(sql -> sql.toLowerCase(java.util.Locale.ROOT).startsWith("insert")));
        assertEquals("upserted", repository.findById(100L).label);
        assertEquals("last", repository.findById(302L).label);

        var duplicate = assertThrows(BatchWriteException.class, () -> runtime.upsertBatch(List.of(
                Map.of("id", 100L, "label", "first"),
                Map.of("id", 100L, "label", "duplicate")), 1));
        assertEquals(1, duplicate.fromIndex());
        assertEquals("upserted", repository.findById(100L).label);
        assertTrue(repository.insertBatch(List.of(), 1).rows().isEmpty());
    }

    @Test
    void laterMappedAndSqlObjectChunksRollBackAtTheirOwningBoundary() {
        createBatchTable();
        var repository = new DefaultCrudRepository<BatchEntity, Long>(BatchEntity.class, orm);
        var failure = assertThrows(BatchWriteException.class, () -> repository.insertBatch(List.of(
                new BatchEntity(100L, "valid"), new BatchEntity(101L, "valid"),
                new BatchEntity(102L, "a label longer than forty characters is rejected here")), 2));
        assertEquals(2, failure.fromIndex());
        assertEquals(3, failure.toIndex());
        assertNull(repository.findById(100L));

        BatchSql proxy = new RepositoryProxyFactory(BatchRepository.class, jdbi, orm).create(BatchSql.class);
        db.execute("insert into write_batch_probe(id, label) values (100, 'already exists')");
        assertThrows(RuntimeException.class, () -> proxy.insertChunked(List.of(101L, 102L, 100L), "standalone"));
        assertNull(repository.findById(101L));
        assertThrows(RuntimeException.class, () -> txRunner.inTransactionVoid(tx -> {
            tx.getEntityManager().insert(new BatchEntity(110L, "normal ORM"));
            tx.getOperations().execute("insert into write_batch_probe(id, label) values (111, 'explicit SQL')");
            tx.attachDao(BatchSql.class).insertChunked(List.of(112L, 113L, 100L), "joined");
        }));
        assertNull(repository.findById(110L));
        assertNull(repository.findById(111L));
        assertNull(repository.findById(112L));
        assertEquals("already exists", repository.findById(100L).label);
    }

    @Test
    void onlyTransactionOwnerReplaysAfterRealLockConflict() throws Exception {
        createBatchTable();
        var repository = new DefaultCrudRepository<BatchEntity, Long>(BatchEntity.class, orm);
        repository.insertBatch(List.of(new BatchEntity(10L, "left"), new BatchEntity(20L, "right")), 2);

        AtomicInteger attempts = new AtomicInteger();
        try (var blocker = jdbi.open()) {
            blocker.begin();
            blocker.execute("update write_batch_probe set label = 'locked' where id = 20");

            var conflict = assertThrows(BatchWriteException.class, () -> txRunner.inTransaction(tx -> {
                attempts.incrementAndGet();
                shortLockTimeout(tx.getHandle());
                orm.insert(new BatchEntity(100L, "ordinary DAO"));
                db.execute("insert into write_batch_probe(id, label) values (101, 'explicit SQL')");
                return repository.updateByIdBatch(List.of(
                        new BatchEntity(10L, "left changed"), new BatchEntity(20L, "right changed")), 1);
            }));
            assertEquals(1, attempts.get());
            assertEquals(1, conflict.fromIndex());
            assertEquals("left", repository.findById(10L).label);
            assertNull(repository.findById(100L));
            assertNull(repository.findById(101L));

            attempts.set(0);
            var outcome = txRunner.inRetryingTransaction(tx -> {
                if (attempts.incrementAndGet() == 2) {
                    blocker.rollback();
                }
                shortLockTimeout(tx.getHandle());
                orm.insert(new BatchEntity(100L, "ordinary DAO"));
                db.execute("insert into write_batch_probe(id, label) values (101, 'explicit SQL')");
                return repository.updateByIdBatch(List.of(
                        new BatchEntity(10L, "left changed"), new BatchEntity(20L, "right changed")), 1);
            });
            assertEquals(2, attempts.get());
            assertEquals(2, outcome.totalAffectedRows().orElseThrow());
        }
        assertEquals("left changed", repository.findById(10L).label);
        assertEquals("right changed", repository.findById(20L).label);
        assertEquals("ordinary DAO", repository.findById(100L).label);
        assertEquals("explicit SQL", repository.findById(101L).label);
    }

    private void shortLockTimeout(Handle handle) {
        if (getDatabaseType() == DatabaseType.POSTGRESQL) {
            handle.execute("set local lock_timeout = '150ms'");
        } else {
            int previous = handle.createQuery("select @@innodb_lock_wait_timeout").mapTo(int.class).one();
            handle.execute("set session innodb_lock_wait_timeout = 1");
            handle.afterRollback(() -> handle.execute("set session innodb_lock_wait_timeout = " + previous));
            handle.afterCommit(() -> handle.execute("set session innodb_lock_wait_timeout = " + previous));
        }
    }

    private void createBatchTable() {
        String id = getDatabaseType() == DatabaseType.POSTGRESQL
                ? "bigint generated by default as identity" : "bigint auto_increment";
        db.execute("drop table if exists write_batch_probe");
        db.execute("create table write_batch_probe (id " + id
                + " primary key, label varchar(40) not null default 'default label')");
        db.resetDBInfo();
    }

    @java.lang.annotation.Retention(java.lang.annotation.RetentionPolicy.RUNTIME)
    @interface BatchRepository {
    }

    @BatchRepository
    public interface BatchSql {
        @SqlBatch("insert into write_batch_probe(id, label) values(:id, :label)")
        @BatchChunkSize(2)
        int[] insertChunked(@Bind("id") List<Long> ids, @Bind("label") String label);
    }

    @Table(name = "write_batch_probe")
    public static class BatchEntity {
        @Id
        private Long id;

        @net.ximatai.muyun.database.core.annotation.Column
        private String label;

        public BatchEntity() {
        }

        BatchEntity(Long id, String label) {
            this.id = id;
            this.label = label;
        }
    }

    @Test
    void testSqlObjectDaoWorksWithMuYunDatabase(TestInfo testInfo) {
        String tableName = sqlObjectTableName(testInfo.getTestMethod().orElseThrow().getName());
        ensureSqlObjectBasicTable(tableName);
        SqlObjectBasicDao dao = jdbi.onDemand(SqlObjectBasicDao.class);
        String id = dao.insert(tableName, "sql_obj", 19);

        assertNotNull(id);
        assertEquals("sql_obj", dao.findNameById(tableName, id));
    }

    @Test
    void testTxRunnerRollbackAcrossOrmAndSqlObject(TestInfo testInfo) {
        String tableName = sqlObjectTableName(testInfo.getTestMethod().orElseThrow().getName());
        ensureSqlObjectBasicTable(tableName);
        orm.ensureTable(OrmPatchEntity.class);
        String patchId = UUID.randomUUID().toString();

        assertThrows(RuntimeException.class, () ->
                txRunner.inTransactionVoid(ctx -> {
                    SqlObjectBasicDao dao = ctx.attachDao(SqlObjectBasicDao.class);
                    dao.insert(tableName, "tx_rb", 30);

                    OrmPatchEntity patch = new OrmPatchEntity();
                    patch.id = patchId;
                    patch.name = "rollback_name";
                    patch.age = 30;
                    ctx.getEntityManager().insert(patch);

                    throw new RuntimeException("force rollback");
                })
        );

        SqlObjectBasicDao dao = jdbi.onDemand(SqlObjectBasicDao.class);
        assertEquals(0, dao.countByName(tableName, "tx_rb"));
        assertNull(orm.findById(OrmPatchEntity.class, patchId));
    }

    @Test
    void testSqlObjectJsonPluginWorks() {
        orm.ensureTable(OrmJsonEntity.class);
        SqlObjectJsonDao dao = jdbi.onDemand(SqlObjectJsonDao.class);
        String id = UUID.randomUUID().toString();

        Map<String, Object> payload = Map.of(
                "name", "json_user",
                "age", 9
        );

        dao.insert(id, payload);
        String loaded = dao.findPayloadText(id);
        assertNotNull(loaded);
        try {
            Map<String, Object> decoded = new ObjectMapper().readValue(loaded, Map.class);
            assertEquals("json_user", decoded.get("name"));
            assertEquals(9, ((Number) decoded.get("age")).intValue());
        } catch (Exception e) {
            fail("json payload parse failed: " + e.getMessage());
        }
    }
}
