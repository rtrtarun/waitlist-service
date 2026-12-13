package com.assessment.waitlist.persistence;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.assessment.waitlist.model.OfferingConfig;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import java.io.PrintWriter;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.SQLFeatureNotSupportedException;
import java.time.Duration;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.logging.Logger;
import javax.sql.DataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

/**
 * H2-02: {@link PostgresCourseOfferingService#isReady()} against the scratch test database. Enabled like the other
 * PostgreSQL tests, only when TEST_DATABASE_URL is set. The service is built over a pool that each test then breaks
 * in a different way; its offering row (a unique id) is removed afterwards.
 */
@EnabledIfEnvironmentVariable(named = "TEST_DATABASE_URL", matches = ".+")
class PostgresReadinessTest {
    private static final String URL = System.getenv("TEST_DATABASE_URL");
    private static final String OFFERING = "RDY-" + UUID.randomUUID().toString().substring(0, 8);

    private HikariDataSource pool;

    @BeforeEach
    void openPool() {
        pool = Database.createPool(URL, TestDatabaseEnv.user(), TestDatabaseEnv.password(), 2);
        Database.migrate(pool);
    }

    @AfterEach
    void cleanUp() throws SQLException {
        if (pool != null && !pool.isClosed()) {
            try (Connection c = pool.getConnection();
                    var st = c.prepareStatement("DELETE FROM offerings WHERE offering_id = ?")) {
                st.setString(1, OFFERING);
                st.executeUpdate();
            }
            pool.close();
        }
    }

    private PostgresCourseOfferingService serviceOver(DataSource ds) {
        return new PostgresCourseOfferingService(ds, new OfferingConfig(OFFERING, 3, Set.of("CS101")),
                new PostgresLearnerDirectory(pool));
    }

    @Test
    void readyWhenTheDatabaseAnswers() {
        assertTrue(serviceOver(pool).isReady());
    }

    @Test
    void notReadyWhenTheDatabaseGoesAwayAndReadyAgainWhenItReturns() {
        Switchable routed = new Switchable(pool);
        PostgresCourseOfferingService service = serviceOver(routed);
        assertTrue(service.isReady());
        routed.target = new FailingDataSource();
        assertFalse(service.isReady());
        routed.target = pool;
        assertTrue(service.isReady());
    }

    @Test
    void notReadyWhenThePoolIsClosed() {
        Switchable routed = new Switchable(pool);
        PostgresCourseOfferingService service = serviceOver(routed);
        HikariDataSource closed = Database.createPool(URL, TestDatabaseEnv.user(), TestDatabaseEnv.password(), 1);
        closed.close();
        routed.target = closed;
        assertFalse(service.isReady());
    }

    @Test
    void unreachableDatabaseIsReportedNotReadyWithinTheTwoSecondBoundDespiteTheTenSecondPoolTimeout() {
        HikariConfig cfg = new HikariConfig();
        cfg.setJdbcUrl("jdbc:postgresql://127.0.0.1:1/readiness_unreachable");
        cfg.setUsername(TestDatabaseEnv.user());
        cfg.setPassword("pw-" + UUID.randomUUID());
        cfg.setMaximumPoolSize(1);
        cfg.setConnectionTimeout(10_000); // as in Database.createPool: getConnection alone could take 10 s
        cfg.setInitializationFailTimeout(-1); // let the pool exist without a database, as after a database outage
        cfg.setPoolName("readiness-unreachable");
        try (HikariDataSource unreachable = new HikariDataSource(cfg)) {
            Switchable routed = new Switchable(pool);
            PostgresCourseOfferingService service = serviceOver(routed);
            routed.target = unreachable;
            long start = System.nanoTime();
            boolean ready = service.isReady();
            long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
            assertFalse(ready);
            assertTrue(elapsedMs < 3_500, "readiness must answer within about 2 s, took " + elapsedMs + " ms");
        }
    }

    @Test
    void aConnectionThatNeverArrivesIsCutOffAtTheBoundAndTheProbeIsInterrupted() throws Exception {
        BlockingDataSource blocking = new BlockingDataSource();
        Switchable routed = new Switchable(pool);
        PostgresCourseOfferingService service = serviceOver(routed);
        routed.target = blocking;

        long start = System.nanoTime();
        boolean ready = service.isReady(); // the real 2 s bound
        long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);

        assertFalse(ready);
        assertTrue(elapsedMs >= 1_900 && elapsedMs < 3_500, "bound is 2 s, took " + elapsedMs + " ms");
        assertTrue(blocking.interrupted.await(2, TimeUnit.SECONDS), "the abandoned probe must be cancelled");
    }

    @Test
    void theBoundIsConfigurableForCallersThatNeedLess() {
        Switchable routed = new Switchable(pool);
        PostgresCourseOfferingService service = serviceOver(routed);
        routed.target = new BlockingDataSource();
        long start = System.nanoTime();
        assertFalse(service.isReady(Duration.ofMillis(200)));
        assertTrue(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start) < 1_500);
    }

    // ---- test data sources ----

    /** Routes to a replaceable target (the constructor needs a working database once, to ensure the offering row). */
    private static final class Switchable extends NoWrapper {
        volatile DataSource target;

        Switchable(DataSource initial) {
            this.target = initial;
        }

        @Override
        public Connection getConnection() throws SQLException {
            return target.getConnection();
        }
    }

    /** Every connection attempt fails with a message that carries what must never leak. */
    private static final class FailingDataSource extends NoWrapper {
        @Override
        public Connection getConnection() throws SQLException {
            throw new SQLException("FATAL: password authentication failed for user \"waitlist\"");
        }
    }

    /** getConnection blocks until interrupted, like a pool waiting on an unreachable database. */
    private static final class BlockingDataSource extends NoWrapper {
        final CountDownLatch interrupted = new CountDownLatch(1);

        @Override
        public Connection getConnection() throws SQLException {
            try {
                Thread.sleep(60_000);
            } catch (InterruptedException e) {
                interrupted.countDown();
                throw new SQLException("interrupted");
            }
            throw new SQLException("never reached");
        }
    }

    private abstract static class NoWrapper implements DataSource {
        @Override
        public Connection getConnection(String u, String p) throws SQLException {
            return getConnection();
        }

        @Override
        public PrintWriter getLogWriter() {
            return null;
        }

        @Override
        public void setLogWriter(PrintWriter out) {
        }

        @Override
        public void setLoginTimeout(int seconds) {
        }

        @Override
        public int getLoginTimeout() {
            return 0;
        }

        @Override
        public Logger getParentLogger() throws SQLFeatureNotSupportedException {
            throw new SQLFeatureNotSupportedException();
        }

        @Override
        public <T> T unwrap(Class<T> iface) throws SQLException {
            throw new SQLException("not a wrapper");
        }

        @Override
        public boolean isWrapperFor(Class<?> iface) {
            return false;
        }
    }
}
