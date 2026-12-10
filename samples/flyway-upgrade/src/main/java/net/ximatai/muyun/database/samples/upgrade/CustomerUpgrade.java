package net.ximatai.muyun.database.samples.upgrade;

import net.ximatai.muyun.database.core.builder.Column;
import net.ximatai.muyun.database.core.builder.TableWrapper;
import net.ximatai.muyun.database.core.orm.MigrationOptions;
import net.ximatai.muyun.database.core.orm.SchemaManager;
import net.ximatai.muyun.database.jdbi.JdbiDatabaseOperations;
import net.ximatai.muyun.database.jdbi.JdbiMetaDataLoader;
import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.MigrationInfo;
import org.flywaydb.core.api.MigrationVersion;
import org.flywaydb.core.api.output.MigrateResult;
import org.jdbi.v3.core.Jdbi;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;

import static net.ximatai.muyun.database.core.builder.ColumnType.BIGINT;
import static net.ximatai.muyun.database.core.builder.ColumnType.VARCHAR;

public final class CustomerUpgrade {
    private static final String RELEASE = "4";

    private final String url;
    private final String user;
    private final String password;
    private final String schema;
    private final UpgradeLock.Dialect dialect;

    CustomerUpgrade(String url, String user, String password, String schema) {
        this.url = Objects.requireNonNull(url);
        this.user = Objects.requireNonNull(user);
        this.password = Objects.requireNonNull(password);
        this.schema = Objects.requireNonNull(schema);
        if (schema.isBlank()) {
            throw new IllegalArgumentException("UPGRADE_SCHEMA must name an existing schema");
        }
        this.dialect = UpgradeLock.Dialect.fromUrl(url);
    }

    public static void main(String[] args) throws SQLException, InterruptedException {
        if (args.length < 1 || args.length > 2 || !List.of("plan", "migrate").contains(args[0])) {
            throw new IllegalArgumentException("Usage: plan|migrate [target version]");
        }
        CustomerUpgrade upgrade = new CustomerUpgrade(requiredEnv("UPGRADE_JDBC_URL"), requiredEnv("UPGRADE_USER"),
                requiredEnv("UPGRADE_PASSWORD"), requiredEnv("UPGRADE_SCHEMA"));
        String target = args.length == 2 ? args[1] : RELEASE;

        if ("plan".equals(args[0])) {
            upgrade.preflight(target).forEach(System.out::println);
        } else {
            MigrateResult result = upgrade.migrate(target);
            System.out.printf("Applied %d migration(s); target %s is verified.%n", result.migrationsExecuted, target);
        }
    }

    private static String requiredEnv(String name) {
        return Objects.requireNonNull(System.getenv(name), "Set " + name);
    }

    List<String> preflight(String target) {
        return preflight(flyway(target), target);
    }

    private List<String> preflight(Flyway flyway, String target) {
        flyway.validate();
        var info = flyway.info();
        MigrationVersion targetVersion = MigrationVersion.fromVersion(target);
        MigrationInfo current = info.current();
        if (current != null && current.getVersion().compareTo(targetVersion) > 0) {
            throw new IllegalStateException("Database version " + current.getVersion() + " exceeds target " + target);
        }
        if (Arrays.stream(info.all()).noneMatch(migration -> targetVersion.equals(migration.getVersion())
                && migration.getChecksum() != null)) {
            throw new IllegalArgumentException("No migration for target " + target);
        }
        return Arrays.stream(info.all())
                .map(migration -> migration.getVersion() + " " + migration.getState() + " "
                        + migration.getScript() + " checksum=" + migration.getChecksum())
                .toList();
    }

    MigrateResult migrate(String target) throws SQLException, InterruptedException {
        return migrate(target, locations());
    }

    MigrateResult migrate(String target, String... locations) throws SQLException, InterruptedException {
        // A dedicated connection holds the deployment lock across validation,
        // Flyway's history update and MuYun's read-only structural verification.
        try (Connection connection = DriverManager.getConnection(url, user, password)) {
            dialect.acquire(connection, schema);
            Flyway flyway = flyway(target, locations);
            preflight(flyway, target);
            MigrateResult result = flyway.migrate();
            MigrationInfo current = flyway.info().current();
            if (current == null || !MigrationVersion.fromVersion(target).equals(current.getVersion())) {
                throw new IllegalStateException("Flyway did not reach version " + target);
            }
            if (MigrationVersion.fromVersion(RELEASE).equals(current.getVersion())) {
                verifyCustomerStructure();
            }
            return result;
        }
    }

    private void verifyCustomerStructure() {
        Jdbi jdbi = Jdbi.create(url, user, password);
        var operations = new JdbiDatabaseOperations<>(jdbi, new JdbiMetaDataLoader(jdbi), Long.class, "id");
        var model = TableWrapper.withName("upgrade_customer").setSchema(schema)
                .setPrimaryKey(Column.of("id").setType(BIGINT))
                .addColumn(Column.of("legacy_status").setType(VARCHAR).setLength(16).setNullable(false))
                .addColumn(Column.of("tier").setType(VARCHAR).setLength(16).setNullable(false));
        var drift = new SchemaManager(operations).ensureTable(model, MigrationOptions.dryRun());
        if (drift.isChanged()) {
            throw new IllegalStateException("Flyway-owned upgrade_customer has drift: " + drift.getStatements());
        }
    }

    Flyway flyway(String target) {
        return flyway(target, locations());
    }

    private Flyway flyway(String target, String... locations) {
        return Flyway.configure()
                .dataSource(url, user, password)
                .defaultSchema(schema)
                .locations(locations)
                .createSchemas(false)
                .baselineOnMigrate(false)
                .cleanDisabled(true)
                .target(target)
                .outOfOrder(false)
                .validateMigrationNaming(true)
                .validateOnMigrate(true)
                .ignoreMigrationPatterns("*:pending")
                .load();
    }

    private String[] locations() {
        return new String[] {"classpath:db/upgrade/common", "classpath:db/upgrade/" + dialect.location};
    }
}
