package net.ximatai.muyun.database;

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
import org.testcontainers.containers.MySQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.util.Locale;

import static org.junit.jupiter.api.Assertions.*;

@Tag("db")
@Testcontainers
class MySqlTableNameDiscoveryTest {

    @Container
    static final MySQLContainer<?> MYSQL = new MySQLContainer<>("mysql:8.0")
            .withCommand("--lower-case-table-names=0");

    @Test
    void caseSensitiveServerOnlyDiscoversTheExactTable() {
        var jdbi = Jdbi.create(MYSQL.getJdbcUrl(), MYSQL.getUsername(), MYSQL.getPassword());
        jdbi.useHandle(handle -> {
            assertEquals(0, handle.createQuery("select @@lower_case_table_names").mapTo(int.class).one());
            assertTrue(handle.createQuery("select @@version_compile_os").mapTo(String.class).one()
                    .toLowerCase(Locale.ROOT).contains("linux"));
            handle.execute("create table Foo (upper_code int) comment = 'Uppercase table'");
        });

        var loader = new JdbiMetaDataLoader(jdbi);
        var database = new JdbiDatabaseOperations<>(jdbi, loader, Long.class, "id");
        var manager = new SchemaManager(database);
        var upper = TableWrapper.withName("Foo").setComment("Uppercase table")
                .addColumn(Column.of("upper_code").setType(ColumnType.INT));
        var lower = TableWrapper.withName("foo").setComment("Lowercase table")
                .addColumn(Column.of("lower_code").setType(ColumnType.INT));

        assertFalse(manager.ensureTable(upper, MigrationOptions.dryRun()).isChanged());
        var wrongSchemaCase = TableWrapper.withName("Foo")
                .setSchema(MYSQL.getDatabaseName().toUpperCase(Locale.ROOT))
                .addColumn(Column.of("upper_code").setType(ColumnType.INT));
        assertTrue(manager.ensureTable(wrongSchemaCase, MigrationOptions.dryRun()).getChanges().stream()
                .anyMatch(change -> change.getType() == MigrationChange.Type.CREATE_SCHEMA));

        var absent = manager.ensureTable(lower, MigrationOptions.dryRun());
        assertTrue(absent.getChanges().stream().anyMatch(change -> change.getType() == MigrationChange.Type.CREATE_TABLE));
        assertTrue(manager.ensureTable(lower));

        var alignedUpper = manager.ensureTable(upper, MigrationOptions.dryRun());
        var alignedLower = manager.ensureTable(lower, MigrationOptions.dryRun());
        assertFalse(alignedUpper.isChanged(), alignedUpper.getStatements().toString());
        assertFalse(alignedLower.isChanged(), alignedLower.getStatements().toString());
    }
}
