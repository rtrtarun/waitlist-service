package com.assessment.waitlist.persistence;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.assessment.waitlist.api.IdempotentOfferingService;
import com.assessment.waitlist.api.LearnerRegistry;
import com.assessment.waitlist.model.IdempotentOutcome;
import com.assessment.waitlist.model.OfferingConfig;
import com.assessment.waitlist.service.IdempotentOfferingServiceTest;
import com.zaxxer.hikari.HikariDataSource;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

/** The shared Idempotency-Key suite on PostgreSQL, plus what only a database can show. */
@ExtendWith(TestDatabaseEnv.Condition.class)
class PostgresIdempotentOfferingServiceTest extends IdempotentOfferingServiceTest {
    private static final OfferingConfig CONFIG = new OfferingConfig("CS201", 1, Set.of(PREREQ));
    private static HikariDataSource ds;

    @BeforeAll
    static void openPool() {
        ds = Database.createPool(TestDatabaseEnv.url(), TestDatabaseEnv.user(), TestDatabaseEnv.password(), 8);
        Database.migrate(ds);
    }

    @AfterAll
    static void closePool() {
        if (ds != null) {
            ds.close();
        }
    }

    @AfterEach
    void truncate() {
        exec("TRUNCATE registrations, offerings, learners, idempotency_keys");
    }

    @Override
    protected LearnerRegistry createRegistry() {
        truncate();
        return new PostgresLearnerDirectory(ds);
    }

    @Override
    protected IdempotentOfferingService createService() {
        return new PostgresCourseOfferingService(ds, CONFIG, (PostgresLearnerDirectory) directory);
    }

    @Override
    protected void expireStoredResponses() {
        exec("UPDATE idempotency_keys SET created_at = created_at - interval '24 hours 1 second'");
    }

    @Test
    void twoInstancesRacingOnOneKeyExecuteOnce() throws Exception {
        try (HikariDataSource other = Database.createPool(TestDatabaseEnv.url(), TestDatabaseEnv.user(),
                TestDatabaseEnv.password(), 8)) {
            assertRacingDropsRunOnce(List.of(service,
                    new PostgresCourseOfferingService(other, CONFIG, new PostgresLearnerDirectory(other))));
        }
    }

    @Test
    void theOperationAndItsStoredResponseRollBackTogether() {
        assertThrows(IllegalStateException.class, () -> service.enroll("a", context("a", "ENROLL", "a", "k1"), r -> {
            throw new IllegalStateException("injected failure");
        }));

        assertEquals(List.of(), service.getSnapshot().enrolledIds());
        assertEquals(0, rows());
        assertInstanceOf(IdempotentOutcome.Executed.class,
                service.enroll("a", context("a", "ENROLL", "a", "k1"), IdempotentOfferingServiceTest::encode));
    }

    @Test
    void theOperationRollsBackWhenItsResponseCannotBeStored() {
        assertThrows(OfferingStoreException.class, () -> service.enroll("a", context("a", "ENROLL", "a", "k1"),
                r -> new com.assessment.waitlist.model.StoredResponse(100_000, "too large for smallint")));

        assertEquals(List.of(), service.getSnapshot().enrolledIds());
        assertEquals(0, rows());
    }

    @Test
    void laterKeyedRequestsDeleteExpiredRowsAndStoreNoRawKeyOrSubject() throws SQLException {
        service.enroll("a", context("secret-subject", "ENROLL", "a", "secret-key"),
                IdempotentOfferingServiceTest::encode);
        service.enroll("b", context("secret-subject", "ENROLL", "b", "secret-key"),
                IdempotentOfferingServiceTest::encode);
        try (Connection c = ds.getConnection(); Statement st = c.createStatement(); ResultSet rs = st.executeQuery(
                "SELECT scope_hash, request_hash FROM idempotency_keys")) {
            while (rs.next()) {
                assertTrue(rs.getString(1).matches("[0-9a-f]{64}"), "the scope is a digest");
            }
        }
        expireStoredResponses();

        service.drop("a", context("x", "DROP", "a", "k"), IdempotentOfferingServiceTest::encode);

        assertEquals(1, rows(), "only the new row is left");
    }

    private static int rows() {
        try (Connection c = ds.getConnection(); Statement st = c.createStatement();
                ResultSet rs = st.executeQuery("SELECT count(*) FROM idempotency_keys")) {
            rs.next();
            return rs.getInt(1);
        } catch (SQLException e) {
            throw new IllegalStateException(e);
        }
    }

    private static void exec(String sql) {
        try (Connection c = ds.getConnection(); Statement st = c.createStatement()) {
            st.execute(sql);
        } catch (SQLException e) {
            throw new IllegalStateException(e);
        }
    }
}
