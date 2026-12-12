package com.assessment.waitlist.persistence;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import javax.sql.DataSource;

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

    /** Applies schema.sql under an advisory lock so concurrently starting instances do not race on DDL. */
    public static void migrate(DataSource ds) {
        String sql;
        try (InputStream in = Database.class.getResourceAsStream("/db/schema.sql")) {
            if (in == null) {
                throw new IllegalStateException("db/schema.sql is not packaged");
            }
            sql = new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new IllegalStateException("Cannot read schema.sql", e);
        }
        try (Connection c = ds.getConnection()) {
            c.setAutoCommit(false);
            try (Statement st = c.createStatement()) {
                st.execute("SELECT pg_advisory_xact_lock(" + MIGRATION_LOCK_KEY + ")");
                st.execute(sql);
                c.commit();
            } catch (SQLException e) {
                c.rollback();
                throw e;
            }
        } catch (SQLException e) {
            throw new OfferingStoreException("Schema migration failed", e);
        }
    }
}
