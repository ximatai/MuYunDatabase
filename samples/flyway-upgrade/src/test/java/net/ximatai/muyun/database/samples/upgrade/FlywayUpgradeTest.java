package net.ximatai.muyun.database.samples.upgrade;

import org.flywaydb.core.api.FlywayException;
import org.flywaydb.core.api.MigrationState;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.testcontainers.containers.JdbcDatabaseContainer;
import org.testcontainers.containers.MySQLContainer;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;

@Testcontainers
@Tag("db")
class FlywayUpgradeTest {
    @Container
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:17-alpine");

    @Container
    static final MySQLContainer<?> MYSQL = new MySQLContainer<>("mysql:8.0");

    @TempDir
    Path scripts;

    @Test
    void upgradesAndRecoversPostgres() throws Exception {
        exercise(POSTGRES, "public", "postgresql", false);
    }

    @Test
    void upgradesAndRecoversMySql() throws Exception {
        exercise(MYSQL, MYSQL.getDatabaseName(), "mysql", true);
    }

    private void exercise(JdbcDatabaseContainer<?> database, String schema, String dialect, boolean needsRepair)
            throws Exception {
        var upgrade = new CustomerUpgrade(database.getJdbcUrl(), database.getUsername(), database.getPassword(), schema);
        assertEquals(4, upgrade.preflight("4").stream().filter(line -> line.contains("PENDING")).count());
        assertEquals(1, upgrade.migrate("1").migrationsExecuted);
        execute(database, "insert into upgrade_customer (id, legacy_status) values (1, 'VIP'), (2, 'REGULAR')");

        assertEquals(1, upgrade.migrate("2").migrationsExecuted);
        assertEquals(2, count(database, "select count(*) from upgrade_customer where tier is null"));
        assertEquals(1, upgrade.migrate("3").migrationsExecuted);
        assertEquals(1, count(database, "select count(*) from upgrade_customer where id = 1 and tier = 'gold'"));
        assertEquals(1, count(database, "select count(*) from upgrade_customer where id = 2 and tier = 'standard'"));
        assertEquals(0, count(database, "select count(*) from upgrade_customer where tier is null"));

        // Simulate an old writer inserting a NULL after the backfill and before
        // the new constraint. The previous migrations remain committed.
        execute(database, "insert into upgrade_customer (id, legacy_status) values (3, 'VIP')");
        var failure = assertThrows(FlywayException.class, () -> upgrade.migrate("4"));
        assertTrue(failure.getMessage().contains("V4__require_tier.sql"), failure.toString());
        assertEquals(3, count(database, "select count(*) from flyway_schema_history where success and version is not null"));
        assertEquals(0, count(database, "select count(*) from flyway_schema_history where success and version = '4'"));
        assertEquals(1, count(database, "select count(*) from upgrade_customer where tier is null"));
        MigrationState state = Arrays.stream(upgrade.flyway("4").info().all())
                .filter(migration -> migration.getVersion().getVersion().equals("4"))
                .findFirst().orElseThrow().getState();
        assertEquals(needsRepair ? MigrationState.FAILED : MigrationState.PENDING, state);
        if (needsRepair) {
            assertThrows(FlywayException.class, () -> upgrade.preflight("4"));
        }

        // Quiesce old writers, restore the precondition and repair only the
        // observed failed MySQL history entry. PostgreSQL rolled V4 back.
        execute(database, "update upgrade_customer set tier = 'gold' where id = 3 and tier is null");
        if (needsRepair) {
            var repair = upgrade.flyway("4").repair();
            assertEquals(1, repair.migrationsRemoved.size());
            assertTrue(repair.migrationsAligned.isEmpty());
        }

        var ready = new CountDownLatch(2);
        var start = new CountDownLatch(1);
        // Use two independent connections and runner instances, with a third
        // connection keeping both out of the deployment critical section.
        try (var workers = Executors.newFixedThreadPool(2)) {
            var second = new CustomerUpgrade(database.getJdbcUrl(), database.getUsername(), database.getPassword(), schema);
            var firstRun = workers.submit(() -> {
                ready.countDown();
                assertTrue(start.await(5, TimeUnit.SECONDS));
                return upgrade.migrate("4").migrationsExecuted;
            });
            var secondRun = workers.submit(() -> {
                ready.countDown();
                assertTrue(start.await(5, TimeUnit.SECONDS));
                return second.migrate("4").migrationsExecuted;
            });
            try (var lock = database.createConnection("")) {
                UpgradeLock.Dialect.fromUrl(database.getJdbcUrl()).acquire(lock, schema);
                assertTrue(ready.await(5, TimeUnit.SECONDS));
                start.countDown();
                assertThrows(java.util.concurrent.TimeoutException.class, () -> firstRun.get(300, TimeUnit.MILLISECONDS));
                assertThrows(java.util.concurrent.TimeoutException.class, () -> secondRun.get(300, TimeUnit.MILLISECONDS));
                assertEquals(3, count(database, "select count(*) from flyway_schema_history where success and version is not null"));
            }
            assertEquals(List.of(0, 1), Stream.of(firstRun.get(40, TimeUnit.SECONDS), secondRun.get(40, TimeUnit.SECONDS))
                    .sorted().toList());
        }

        assertEquals(0, upgrade.migrate("4").migrationsExecuted);
        assertEquals(4, count(database, "select count(*) from flyway_schema_history where success and version is not null"));
        assertEquals(4, upgrade.preflight("4").stream().filter(line -> line.contains("SUCCESS")).count());
        assertEquals(0, count(database, "select count(*) from upgrade_customer where tier is null"));
        assertThrows(SQLException.class, () -> execute(database, """
                insert into upgrade_customer (id, legacy_status, tier) values (4, 'VIP', null)
                """));
        assertThrows(RuntimeException.class, () -> upgrade.migrate("3"));

        Path modified = Files.createDirectory(scripts.resolve(dialect));
        for (String migration : List.of("V1__create_customer.sql", "V2__add_nullable_tier.sql", "V3__backfill_tier.sql",
                "V4__require_tier.sql")) {
            String location = migration.startsWith("V4") ? dialect : "common";
            try (var resource = getClass().getResourceAsStream("/db/upgrade/" + location + "/" + migration)) {
                Files.copy(resource, modified.resolve(migration));
            }
        }
        Files.writeString(modified.resolve("V3__backfill_tier.sql"),
                "update upgrade_customer set tier = 'edited' where tier is null;");
        var mismatch = assertThrows(FlywayException.class, () -> upgrade.migrate("4", "filesystem:" + modified));
        assertTrue(mismatch.getMessage().contains("checksum"), mismatch.toString());
        assertEquals(4, count(database, "select count(*) from flyway_schema_history where success and version is not null"));
        assertEquals(0, count(database, "select count(*) from upgrade_customer where tier = 'edited'"));
    }

    private void execute(JdbcDatabaseContainer<?> database, String sql) throws SQLException {
        try (var connection = DriverManager.getConnection(database.getJdbcUrl(), database.getUsername(), database.getPassword());
             var statement = connection.createStatement()) {
            statement.execute(sql);
        }
    }

    private int count(JdbcDatabaseContainer<?> database, String sql) throws SQLException {
        try (var connection = DriverManager.getConnection(database.getJdbcUrl(), database.getUsername(), database.getPassword());
             var statement = connection.createStatement();
             var rows = statement.executeQuery(sql)) {
            assertTrue(rows.next());
            return rows.getInt(1);
        }
    }
}
