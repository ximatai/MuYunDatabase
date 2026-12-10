package net.ximatai.muyun.database.spring.boot;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import net.ximatai.muyun.database.core.IDatabaseOperations;
import net.ximatai.muyun.database.core.builder.Index;
import net.ximatai.muyun.database.core.orm.AggregateQuery;
import net.ximatai.muyun.database.core.orm.Criteria;
import net.ximatai.muyun.database.core.orm.PageRequest;
import net.ximatai.muyun.database.core.orm.Sort;
import net.ximatai.muyun.database.core.orm.MuYunEntitySchemaCustomizer;
import net.ximatai.muyun.database.core.orm.SimpleEntityManager;
import net.ximatai.muyun.database.jdbi.JdbiMetaDataLoader;
import net.ximatai.muyun.database.spring.boot.txprobe.TxProbeBeanEntity;
import net.ximatai.muyun.database.spring.boot.txprobe.TxProbeBeanRepository;
import net.ximatai.muyun.database.spring.boot.txprobe.TxProbeOrmEntity;
import net.ximatai.muyun.database.spring.boot.txprobe.TxProbeRepository;
import net.ximatai.muyun.database.spring.boot.sql.annotation.EnableMuYunRepositories;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.transaction.annotation.EnableTransactionManagement;
import org.springframework.transaction.annotation.Transactional;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import javax.sql.DataSource;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@Tag("db")
@Testcontainers(disabledWithoutDocker = true)
class MuYunDatabaseStarterTransactionalIntegrationTest {

    @Container
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:17-alpine")
            .withDatabaseName("testdb")
            .withUsername("testuser")
            .withPassword("testpass");

    private final ApplicationContextRunner contextRunner = new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(MuYunDatabaseAutoConfiguration.class))
            .withUserConfiguration(PostgresDataSourceConfig.class, TxIntegrationConfig.class);

    @Test
    void mappedRepositoryExecutesSeekLookupAndAggregation() {
        contextRunner.run(context -> {
            TxProbeService service = context.getBean(TxProbeService.class);
            service.prepareSchema();
            service.verifyRepositoryReadOperations();
        });
    }

    @Test
    void shouldRollbackCrudAndCustomSqlWhenUsingUnifiedRepository() {
        contextRunner.run(context -> {
            TxProbeService service = context.getBean(TxProbeService.class);
            service.prepareSchema();

            assertThrows(RuntimeException.class, service::insertBothThenFail);

            assertEquals(0, service.countSqlRows());
            assertEquals(0, service.countOrmRows());
        });
    }

    @Test
    void laterSqlBatchChunkRollsBackSpringCrudAndExplicitWrites() {
        contextRunner.run(context -> {
            TxProbeService service = context.getBean(TxProbeService.class);
            service.prepareSchema();

            assertThrows(RuntimeException.class, service::failStandaloneSqlBatch);
            assertEquals(0, service.countSqlRows());

            assertThrows(RuntimeException.class, service::insertBatchesThenFail);
            assertEquals(0, service.countSqlRows());
            assertEquals(0, service.countOrmRows());
        });
    }

    @Test
    void shouldMapEntityFromSqlQueryWithoutRegisterBeanMapper() {
        contextRunner.run(context -> {
            TxProbeService service = context.getBean(TxProbeService.class);
            service.prepareSchema();

            String id = UUID.randomUUID().toString();
            service.insertBean(id, "bean_row");
            TxProbeBeanEntity loaded = service.findBeanByIdViaSql(id);

            assertNotNull(loaded);
            assertEquals(id, loaded.getId());
            assertEquals("bean_row", loaded.getName());
        });
    }

    @Test
    void shouldSerializeConcurrentSchemaMigrationsWithPostgresSessionLock() {
        contextRunner.run(context -> {
            MuYunSchemaMigrationCoordinator coordinator = context.getBean(MuYunSchemaMigrationCoordinator.class);
            CountDownLatch firstEntered = new CountDownLatch(1);
            CountDownLatch releaseFirst = new CountDownLatch(1);
            CountDownLatch secondStarted = new CountDownLatch(1);
            CountDownLatch secondEntered = new CountDownLatch(1);

            try (ExecutorService executor = Executors.newFixedThreadPool(2)) {
                Future<?> first = executor.submit(() -> coordinator.runMigration(() -> {
                    firstEntered.countDown();
                    await(releaseFirst);
                }));
                assertTrue(awaitWithin(firstEntered, 5, TimeUnit.SECONDS));

                Future<?> second = executor.submit(() -> {
                    secondStarted.countDown();
                    coordinator.runMigration(secondEntered::countDown);
                });
                assertTrue(awaitWithin(secondStarted, 5, TimeUnit.SECONDS));
                assertFalse(awaitWithin(secondEntered, 500, TimeUnit.MILLISECONDS));

                releaseFirst.countDown();
                awaitFuture(first);
                assertTrue(awaitWithin(secondEntered, 5, TimeUnit.SECONDS));
                awaitFuture(second);
            }
        });
    }

    @Test
    void shouldApplyAdvancedSchemaCustomizationToAnOrmEntity() {
        contextRunner.run(context -> {
            JdbiMetaDataLoader loader = context.getBean(JdbiMetaDataLoader.class);

            assertTrue(loader.getIndexList("public", "tx_probe_orm").stream()
                    .anyMatch(index -> "idx_tx_probe_named_rows".equals(index.getName())
                            && index.getPredicate() != null));
        });
    }

    private static void await(CountDownLatch latch) {
        try {
            if (!latch.await(5, TimeUnit.SECONDS)) {
                throw new IllegalStateException("Timed out waiting for migration test latch");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted while waiting for migration test latch", e);
        }
    }

    private static boolean awaitWithin(CountDownLatch latch, long timeout, TimeUnit unit) {
        try {
            return latch.await(timeout, unit);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted while waiting for migration test latch", e);
        }
    }

    private static void awaitFuture(Future<?> future) {
        try {
            future.get(5, TimeUnit.SECONDS);
        } catch (Exception e) {
            throw new IllegalStateException("Concurrent migration failed", e);
        }
    }

    @Configuration(proxyBeanMethods = false)
    static class PostgresDataSourceConfig {
        @Bean(destroyMethod = "close")
        DataSource dataSource() {
            HikariConfig config = new HikariConfig();
            config.setJdbcUrl(POSTGRES.getJdbcUrl());
            config.setUsername(POSTGRES.getUsername());
            config.setPassword(POSTGRES.getPassword());
            config.setDriverClassName(POSTGRES.getDriverClassName());
            return new HikariDataSource(config);
        }
    }

    @Configuration(proxyBeanMethods = false)
    @EnableTransactionManagement
    @EnableMuYunRepositories(basePackageClasses = TxProbeRepository.class)
    static class TxIntegrationConfig {

        @Bean
        MuYunEntitySchemaCustomizer<TxProbeOrmEntity> txProbeOrmSchema() {
            return MuYunEntitySchemaCustomizer.forEntity(
                    TxProbeOrmEntity.class,
                    table -> table.addIndex(
                            new Index("v_name", false)
                                    .named("idx_tx_probe_named_rows")
                                    .predicate("v_name is not null"))
            );
        }

        @Bean
        TxProbeService txProbeService(IDatabaseOperations<?> operations,
                                      SimpleEntityManager entityManager,
                                      TxProbeRepository repository,
                                      TxProbeBeanRepository beanRepository) {
            return new TxProbeService(operations, entityManager, repository, beanRepository);
        }
    }

    static class TxProbeService {
        private final IDatabaseOperations<?> operations;
        private final SimpleEntityManager entityManager;
        private final TxProbeRepository repository;
        private final TxProbeBeanRepository beanRepository;

        TxProbeService(IDatabaseOperations<?> operations,
                       SimpleEntityManager entityManager,
                       TxProbeRepository repository,
                       TxProbeBeanRepository beanRepository) {
            this.operations = operations;
            this.entityManager = entityManager;
            this.repository = repository;
            this.beanRepository = beanRepository;
        }

        void prepareSchema() {
            operations.execute("create table if not exists tx_probe_sql(id varchar(64) primary key, v_name varchar(64))");
            entityManager.ensureTable(TxProbeOrmEntity.class);
            entityManager.ensureTable(TxProbeBeanEntity.class);
            operations.execute("delete from tx_probe_sql");
            operations.execute("delete from tx_probe_orm");
            operations.execute("delete from tx_probe_bean");
        }

        @Transactional
        public void insertBothThenFail() {
            repository.insertSql(UUID.randomUUID().toString(), "sql_row");

            TxProbeOrmEntity entity = new TxProbeOrmEntity();
            entity.id = UUID.randomUUID().toString();
            entity.name = "orm_row";
            repository.insert(entity);

            throw new RuntimeException("force rollback");
        }

        void verifyRepositoryReadOperations() {
            repository.insertBatch(List.of(probeEntity("a"), probeEntity("b")), 2);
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
            repository.insert(probeEntity("ordinary"));
            assertEquals(2, repository.insertBatch(List.of(probeEntity("batch-1"), probeEntity("batch-2")), 1)
                    .totalAffectedRows().orElseThrow());
            repository.insertSqlBatch(List.of("sql-1", "sql-2", "existing"), "batch SQL");
        }

        private TxProbeOrmEntity probeEntity(String id) {
            TxProbeOrmEntity entity = new TxProbeOrmEntity();
            entity.id = id;
            entity.name = "orm";
            return entity;
        }

        int countSqlRows() {
            return repository.countSqlRows();
        }

        int countOrmRows() {
            Map<String, Object> row = operations.row("select count(*) as c from tx_probe_orm", Map.of());
            return ((Number) row.get("c")).intValue();
        }

        void insertBean(String id, String name) {
            TxProbeBeanEntity entity = new TxProbeBeanEntity();
            entity.setId(id);
            entity.setName(name);
            beanRepository.insert(entity);
        }

        TxProbeBeanEntity findBeanByIdViaSql(String id) {
            return beanRepository.findBeanByIdViaSql(id);
        }
    }
}
