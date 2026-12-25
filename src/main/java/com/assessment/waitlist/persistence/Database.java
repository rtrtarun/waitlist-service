package com.assessment.waitlist.persistence;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import org.flywaydb.core.Flyway;

/** Connection pool creation and idempotent schema migration. Credentials are never logged. */
public final class Database {
    private static final long MIGRATION_LOCK_KEY = 727001L;
    private static final System.Logger LOG = System.getLogger(Database.class.getName());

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
     *
     * <p>The lock and Flyway use connections of their own, opened from the pool's URL, so that
     * DB_POOL_SIZE=1, or several callers sharing one pool, cannot starve a migration. The lock is a session lock: the
     * URL must reach PostgreSQL directly or through a session-mode pooler. The lock connection is opened first, with
     * the driver, because Flyway's own connection error quotes the JDBC URL.
     */
    public static void migrate(HikariDataSource pool) {
        migrate(pool, pool.getUsername(), pool.getPassword());
    }

    /**
     * As {@link #migrate(HikariDataSource)}, with the lock and Flyway on connections of the migrator account, so the
     * pool's account needs no DDL rights. Its DML rights on the new objects come from the migrator's default
     * privileges (docker/postgres/roles.sql); its write access to Flyway's history table is taken away here, also
     * when a migration fails after Flyway has created that table.
     */
    public static void migrate(HikariDataSource pool, String migratorUser, String migratorPassword) {
        String url = pool.getJdbcUrl();
        // Closing the connection releases the session lock, also when the migration fails.
        try (Connection lock = DriverManager.getConnection(url, migratorUser, migratorPassword);
                Statement st = lock.createStatement()) {
            st.execute("SELECT pg_advisory_lock(" + MIGRATION_LOCK_KEY + ")");
            Flyway flyway = Flyway.configure()
                    .dataSource(url, migratorUser, migratorPassword)
                    .locations("classpath:db/migration")
                    .failOnMissingLocations(true)
                    .baselineOnMigrate(true)
                    .baselineVersion("0")
                    .load();
            String appUser = migratorUser.equals(pool.getUsername()) ? null : pool.getUsername();
            int applied;
            try {
                applied = flyway.migrate().migrationsExecuted;
            } catch (RuntimeException e) {
                try {
                    protectHistory(lock, appUser);
                } catch (SQLException | RuntimeException revoke) {
                    e.addSuppressed(revoke);
                }
                throw e;
            }
            protectHistory(lock, appUser);
            LOG.log(System.Logger.Level.INFO, "Schema migrations applied: {0}", String.valueOf(applied));
        } catch (SQLException | RuntimeException e) {
            throw new OfferingStoreException("Schema migration failed", e);
        }
    }

    /**
     * The default privileges also cover Flyway's history table, which the app account must not be able to edit.
     * Does nothing without a separate app account ({@code appUser} null) or before the table exists.
     */
    private static void protectHistory(Connection migrator, String appUser) throws SQLException {
        if (appUser == null) {
            return;
        }
        try (PreparedStatement ps = migrator.prepareStatement(
                "SELECT format('REVOKE INSERT, UPDATE, DELETE ON flyway_schema_history FROM %I', ?::text) "
                        + "WHERE to_regclass('flyway_schema_history') IS NOT NULL")) {
            ps.setString(1, appUser);
            try (ResultSet rs = ps.executeQuery(); Statement st = migrator.createStatement()) {
                if (rs.next()) {
                    st.execute(rs.getString(1));
                }
            }
        }
    }
}
