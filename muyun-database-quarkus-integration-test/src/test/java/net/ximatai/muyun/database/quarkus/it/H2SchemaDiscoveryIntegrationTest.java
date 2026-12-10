package net.ximatai.muyun.database.quarkus.it;

import net.ximatai.muyun.database.core.builder.Column;
import net.ximatai.muyun.database.core.builder.ColumnType;
import net.ximatai.muyun.database.core.builder.TableWrapper;
import net.ximatai.muyun.database.core.metadata.DBInfo;
import net.ximatai.muyun.database.core.orm.Criteria;
import net.ximatai.muyun.database.core.orm.MigrationChange;
import net.ximatai.muyun.database.core.orm.MigrationOptions;
import net.ximatai.muyun.database.core.orm.RuntimeTableGateway;
import net.ximatai.muyun.database.core.orm.SchemaManager;
import net.ximatai.muyun.database.core.orm.TableMeta;
import net.ximatai.muyun.database.jdbi.JdbiDatabaseOperations;
import net.ximatai.muyun.database.jdbi.JdbiMetaDataLoader;
import org.jdbi.v3.core.Jdbi;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.Properties;

import static org.junit.jupiter.api.Assertions.*;

@Tag("quarkus-it")
class H2SchemaDiscoveryIntegrationTest {

    @Test
    void createsAndRediscoversCommentedTableOnTheSmokeDataSource() throws IOException {
        var jdbi = smokeJdbi();
        var database = new JdbiDatabaseOperations<>(jdbi, new JdbiMetaDataLoader(jdbi), Long.class, "id");
        var manager = new SchemaManager(database);
        String tableName = "h2_targeted_schema_discovery";
        var model = TableWrapper.withName(tableName)
                .setComment("H2 table comment")
                .setPrimaryKey(Column.of("id").setType(ColumnType.BIGINT))
                .addColumn(Column.of("code").setType(ColumnType.VARCHAR).setLength(64).setComment("H2 column comment"));

        database.execute("drop table if exists public." + tableName);
        try {
            var created = manager.ensureTable(model, MigrationOptions.execute());
            assertTrue(created.getChanges().stream().anyMatch(change -> change.getType() == MigrationChange.Type.CREATE_TABLE));
            long rows = jdbi.withHandle(handle -> handle.createQuery("select count(*) from public." + tableName)
                    .mapTo(long.class).one());
            assertEquals(0L, rows);
            var existing = manager.ensureTable(model, MigrationOptions.dryRun());
            assertFalse(existing.isChanged(), existing.getStatements().toString());
        } finally {
            database.execute("drop table if exists public." + tableName);
        }
    }

    @Test
    void batchKeyReadsProjectAndGroupOnTheSmokeDataSource() throws IOException {
        var jdbi = smokeJdbi();
        var database = new JdbiDatabaseOperations<>(jdbi, new JdbiMetaDataLoader(jdbi), Long.class, "id");
        assertEquals(DBInfo.Type.POSTGRESQL, database.getDBInfo().getDatabaseType());
        database.execute("""
                create table public.h2_batch_key_read (
                    id bigint primary key,
                    lookup_key integer not null,
                    code varchar(64) not null
                )
                """);
        try {
            database.execute("insert into public.h2_batch_key_read values (3, 20, 'C'), (1, 10, 'A'), (2, 20, 'B')");
            var gateway = RuntimeTableGateway.of(database, TableMeta.builder("h2_batch_key_read")
                    .id("id", "id", ColumnType.BIGINT, Long.class)
                    .field("lookupKey", "lookup_key", ColumnType.INT, Integer.class)
                    .field("code", "code", ColumnType.VARCHAR, String.class)
                    .build());

            var found = gateway.findFieldsByKeys("id", List.of(3L, 1L), List.of("code"), Criteria.of(), 2);
            assertEquals(List.of(3L, 1L), List.copyOf(found.keySet()));
            assertEquals(Map.of(3L, Map.of("code", "C"), 1L, Map.of("code", "A")), found);

            var grouped = gateway.groupFieldsByKeys("lookupKey", List.of(20, 10), List.of("code"), Criteria.of(), 2);
            assertEquals(List.of(20, 10), List.copyOf(grouped.keySet()));
            assertEquals(List.of(Map.of("code", "B"), Map.of("code", "C")), grouped.get(20));
            assertEquals(List.of(Map.of("code", "A")), grouped.get(10));
        } finally {
            database.execute("drop table public.h2_batch_key_read");
        }
    }

    private Jdbi smokeJdbi() throws IOException {
        var settings = new Properties();
        try (var resource = getClass().getResourceAsStream("/application.properties")) {
            settings.load(resource);
        }
        return Jdbi.create(settings.getProperty("quarkus.datasource.jdbc.url"),
                settings.getProperty("quarkus.datasource.username"), settings.getProperty("quarkus.datasource.password"));
    }
}
