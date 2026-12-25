package com.assessment.waitlist.persistence;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import javax.sql.DataSource;
import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.FlywayException;
import org.flywaydb.core.api.configuration.FluentConfiguration;

/** Connection pool creation and idempotent schema migration. Credentials are never logged. */
public final class Database {
    private static final long MIGRATION_LOCK_KEY = 727001L;

    private Database() {}

    public static HikariDataSource createPool(String jdbcUrl, String user, String password, int maxPoolSize) {
        HikariConfig cfg = new HikariConfig();
        cfg.setJdbcUrl(jdbcUrl);
        cfg.setUsername(user);
        cfg.setPassword(password);
        cfg.setMaximumPoolSize(maxPoolSize);
        cfg.setConnectionTimeout(10_000);
        cfg.setPoolName("waitlist-pool");
        return new HikariDataSource(cfg);
    }

    /**
     * Applies the versioned scripts in db/migration with Flyway, one instance at a time. Each script runs in a
     * transaction, so a failure leaves no half step.
     *
     * <p>Flyway's own lock is not enough with {@code baselineOnMigrate}: an instance can see the history table that
     * another has just created, still empty, and fail to baseline it. So an advisory lock is held around the whole
     * run, on the same key the pre-Flyway service used, which also orders it against an older instance still starting.
     *
     * <p>A database created before Flyway (non-empty, no history table) is baselined at version 0, so V1 still runs
     * against it. V1 only creates what is missing, which keeps existing rows and also covers a schema that holds
     * unrelated objects but not the service's tables.
     */
    public static void migrate(DataSource ds) {
        FluentConfiguration config = Flyway.configure()
                .locations("classpath:db/migration")
                .failOnMissingLocations(true)
                .baselineOnMigrate(true)
                .baselineVersion("0");
        // The lock and Flyway use connections of their own, not the request pool's, so that DB_POOL_SIZE=1, or
        // several callers sharing one pool, cannot starve a migration.
        if (ds instanceof HikariDataSource pool) {
            config.dataSource(pool.getJdbcUrl(), pool.getUsername(), pool.getPassword());
        } else {
            config.dataSource(ds);
        }
        // Closing the connection releases the session lock, also when the migration fails.
        try (Connection lock = config.getDataSource().getConnection(); Statement st = lock.createStatement()) {
            st.execute("SELECT pg_advisory_lock(" + MIGRATION_LOCK_KEY + ")");
            config.load().migrate();
        } catch (SQLException | FlywayException e) {
            throw new OfferingStoreException("Schema migration failed", e);
        }
    }
}
