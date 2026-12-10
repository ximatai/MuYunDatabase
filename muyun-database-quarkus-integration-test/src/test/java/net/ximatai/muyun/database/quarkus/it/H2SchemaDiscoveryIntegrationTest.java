package net.ximatai.muyun.database.quarkus.it;

import net.ximatai.muyun.database.core.builder.Column;
import net.ximatai.muyun.database.core.builder.ColumnType;
import net.ximatai.muyun.database.core.builder.TableWrapper;
import net.ximatai.muyun.database.core.orm.MigrationChange;
import net.ximatai.muyun.database.core.orm.MigrationOptions;
import net.ximatai.muyun.database.core.orm.SchemaManager;
import net.ximatai.muyun.database.jdbi.JdbiDatabaseOperations;
import net.ximatai.muyun.database.jdbi.JdbiMetaDataLoader;
import org.jdbi.v3.core.Jdbi;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.util.Properties;

import static org.junit.jupiter.api.Assertions.*;

@Tag("quarkus-it")
class H2SchemaDiscoveryIntegrationTest {

    @Test
    void createsAndRediscoversCommentedTableOnTheSmokeDataSource() throws Exception {
        var settings = new Properties();
        try (var resource = getClass().getResourceAsStream("/application.properties")) {
            settings.load(resource);
        }
        var jdbi = Jdbi.create(settings.getProperty("quarkus.datasource.jdbc.url"),
                settings.getProperty("quarkus.datasource.username"), settings.getProperty("quarkus.datasource.password"));
        var loader = new JdbiMetaDataLoader(jdbi);
        var database = new JdbiDatabaseOperations<>(jdbi, loader, Long.class, "id");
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
}
