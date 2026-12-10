package net.ximatai.muyun.database.quarkus.it;

import io.quarkus.test.common.QuarkusTestResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.transaction.Transactional;
import net.ximatai.muyun.database.core.IDatabaseOperations;
import net.ximatai.muyun.database.core.annotation.Column;
import net.ximatai.muyun.database.core.annotation.Id;
import net.ximatai.muyun.database.core.annotation.Table;
import net.ximatai.muyun.database.core.builder.ColumnType;
import net.ximatai.muyun.database.core.orm.AggregateQuery;
import net.ximatai.muyun.database.core.orm.Criteria;
import net.ximatai.muyun.database.core.orm.PageRequest;
import net.ximatai.muyun.database.core.orm.Sort;
import net.ximatai.muyun.database.core.orm.EntityDao;
import net.ximatai.muyun.database.quarkus.MuYunRepository;
import org.jdbi.v3.sqlobject.customizer.Bind;
import org.jdbi.v3.sqlobject.statement.BatchChunkSize;
import org.jdbi.v3.sqlobject.statement.SqlBatch;
import org.jdbi.v3.sqlobject.statement.SqlQuery;
import org.jdbi.v3.sqlobject.statement.SqlUpdate;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

@Tag("quarkus-it")
@QuarkusTest
@TestProfile(QuarkusPostgresMatrixIntegrationTest.PostgresProfile.class)
@QuarkusTestResource(value = PostgresTestResource.class, restrictToAnnotatedClass = true)
class QuarkusTransactionIntegrationTest {

    @Inject
    TxProbeService service;

    @Test
    void mappedRepositoryExecutesSeekLookupAndAggregation() {
        service.prepareSchema();
        service.verifyRepositoryReadOperations();
    }

    @Test
    void transactionalServiceRollsBackEntityDaoAndSqlObjectWrites() {
        service.prepareSchema();

        assertThrows(RuntimeException.class, service::insertBothThenFail);

        assertEquals(0, service.countSqlRows());
        assertEquals(0, service.countOrmRows());
    }

    @Test
    void laterSqlBatchChunkRollsBackQuarkusCrudAndExplicitWrites() {
        service.prepareSchema();

        assertThrows(RuntimeException.class, service::failStandaloneSqlBatch);
        assertEquals(0, service.countSqlRows());

        assertThrows(RuntimeException.class, service::insertBatchesThenFail);
        assertEquals(0, service.countSqlRows());
        assertEquals(0, service.countOrmRows());
    }

    @ApplicationScoped
    @SuppressWarnings({"rawtypes", "unchecked"})
    public static class TxProbeService {
        @Inject
        TxProbeRepository repository;

        @Inject
        IDatabaseOperations operations;

        void prepareSchema() {
            operations.execute("create table if not exists public.tx_probe_sql(id varchar(64) primary key, v_name varchar(64))");
            repository.ensureTable();
            operations.execute("delete from public.tx_probe_sql");
            operations.execute("delete from public.tx_probe_orm");
        }

        @Transactional
        public void insertBothThenFail() {
            repository.insertSql(UUID.randomUUID().toString(), "sql_row");
            repository.insert(new TxProbeEntity(UUID.randomUUID().toString(), "orm_row"));
            throw new RuntimeException("force rollback");
        }

        void verifyRepositoryReadOperations() {
            repository.insertBatch(List.of(new TxProbeEntity("a", "orm"), new TxProbeEntity("b", "orm")), 2);
            Criteria criteria = Criteria.of().eq("name", "orm");
            Sort byId = Sort.asc("id");
            var page = PageRequest.of(1, 1);
            assertEquals(List.of(Map.of("id", "a")), repository.queryFields(List.of("id"), criteria, page, byId));
            var first = repository.seek(criteria, 1, null, byId);
            assertEquals(1, first.records().size());
            assertEquals(List.of(Map.of("id", "b")), repository
                    .seekFields(List.of("id"), criteria, 1, first.nextCursor(), byId).records());
            assertEquals(java.util.Set.of("a", "b"),
                    repository.findByKeys("id", List.of("b", "a", "missing"), criteria, 1).keySet());
            assertEquals(Map.of("a", Map.of("id", "a")),
                    repository.findFieldsByKeys("id", List.of("a"), List.of("id"), criteria, 1));
            assertEquals(2, repository.groupByKeys("name", List.of("orm"), criteria, 1).get("orm").size());
            assertEquals(2, repository.groupFieldsByKeys("name", List.of("orm"),
                    List.of("id"), criteria, 1).get("orm").size());
            var aggregate = AggregateQuery.builder().groupBy("name").count("total").build();
            assertEquals(2L, repository.aggregateResult(criteria, aggregate).rows().getFirst().value("total"));
            assertEquals(1L, repository.pageAggregate(criteria, aggregate, page).getTotal());
        }

        void failStandaloneSqlBatch() {
            repository.insertSqlBatch(List.of("standalone-1", "standalone-2", "standalone-1"), "batch");
        }

        @Transactional
        public void insertBatchesThenFail() {
            repository.insertSql("existing", "single SQL");
            repository.insert(new TxProbeEntity("ordinary", "orm"));
            assertEquals(2, repository.insertBatch(List.of(new TxProbeEntity("batch-1", "orm"),
                    new TxProbeEntity("batch-2", "orm")), 1).totalAffectedRows().orElseThrow());
            repository.insertSqlBatch(List.of("sql-1", "sql-2", "existing"), "batch SQL");
        }

        int countSqlRows() {
            return repository.countSqlRows();
        }

        int countOrmRows() {
            Map<String, Object> row = operations.row("select count(*) as c from public.tx_probe_orm", Map.of());
            return row.values().stream()
                    .findFirst()
                    .map(Number.class::cast)
                    .map(Number::intValue)
                    .orElse(0);
        }
    }

    @MuYunRepository
    public interface TxProbeRepository extends EntityDao<TxProbeEntity, String> {
        @SqlUpdate("insert into public.tx_probe_sql(id, v_name) values(:id, :name)")
        int insertSql(@Bind("id") String id, @Bind("name") String name);

        @SqlBatch("insert into public.tx_probe_sql(id, v_name) values(:id, :name)")
        @BatchChunkSize(2)
        int[] insertSqlBatch(@Bind("id") List<String> ids, @Bind("name") String name);

        @SqlQuery("select count(*) from public.tx_probe_sql")
        Integer countSqlRows();
    }

    @Table(name = "tx_probe_orm", schema = "public")
    public static class TxProbeEntity {
        @Id
        @Column(name = "id", type = ColumnType.VARCHAR, length = 64, nullable = false)
        private String id;

        @Column(name = "v_name", type = ColumnType.VARCHAR, length = 64)
        private String name;

        public TxProbeEntity() {
        }

        TxProbeEntity(String id, String name) {
            this.id = id;
            this.name = name;
        }

        public String getId() {
            return id;
        }

        public void setId(String id) {
            this.id = id;
        }

        public String getName() {
            return name;
        }

        public void setName(String name) {
            this.name = name;
        }
    }
}
