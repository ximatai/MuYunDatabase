package net.ximatai.muyun.database.samples.upgrade;

import java.sql.Connection;
import java.sql.SQLException;
import java.time.Duration;
import java.util.concurrent.TimeUnit;

final class UpgradeLock {
    private static final Duration TIMEOUT = Duration.ofSeconds(30);

    private UpgradeLock() {}

    enum Dialect {
        POSTGRESQL("postgresql", "select pg_try_advisory_lock(hashtextextended(?, 0))"),
        MYSQL("mysql", "select get_lock(concat('muyun-flyway-', left(sha2(?, 256), 48)), 0)");

        final String location;
        private final String sql;

        Dialect(String location, String sql) {
            this.location = location;
            this.sql = sql;
        }

        static Dialect fromUrl(String url) {
            for (Dialect dialect : values()) {
                if (url.startsWith("jdbc:" + dialect.location + ":")) {
                    return dialect;
                }
            }
            throw new IllegalArgumentException("Expected a PostgreSQL or MySQL JDBC URL");
        }

        void acquire(Connection connection, String schema) throws SQLException, InterruptedException {
            long start = System.nanoTime();
            try (var statement = connection.prepareStatement(sql)) {
                // Closing the standalone JDBC connection releases the session lock.
                statement.setString(1, "muyun-flyway-upgrade:" + schema);
                statement.setQueryTimeout((int) TIMEOUT.toSeconds());
                do {
                    try (var result = statement.executeQuery()) {
                        if (!result.next()) {
                            throw new SQLException("Database returned no result for the deployment lock");
                        }
                        if (result.getBoolean(1)) {
                            return;
                        }
                        if (result.wasNull()) {
                            throw new SQLException("Database failed to acquire the deployment lock");
                        }
                    }
                    TimeUnit.MILLISECONDS.sleep(100);
                } while (System.nanoTime() - start < TIMEOUT.toNanos());
            }
            throw new IllegalStateException("Timed out waiting for the Flyway deployment lock in " + schema);
        }
    }
}
