package com.assessment.waitlist.persistence;

import com.assessment.waitlist.api.CourseOfferingService;
import com.assessment.waitlist.api.LearnerRegistry;
import com.assessment.waitlist.model.OfferingConfig;
import com.assessment.waitlist.service.CourseOfferingServiceTest;
import com.zaxxer.hikari.HikariDataSource;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Set;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.extension.ExtendWith;

/**
 * Runs the full shared behavioral suite against PostgreSQL. Uses TRUNCATE, so it runs only against a scratch
 * database: the one named by TEST_DATABASE_URL (e.g. via `docker compose --profile test run --rm tests`) or, when
 * that is unset, a throwaway Testcontainers PostgreSQL. With neither it is skipped with a message (TestDatabaseEnv).
 */
@ExtendWith(TestDatabaseEnv.Condition.class)
class PostgresCourseOfferingServiceTest extends CourseOfferingServiceTest {
    private static HikariDataSource ds;

    @BeforeAll
    static void openPool() {
        ds = Database.createPool(TestDatabaseEnv.url(),
                TestDatabaseEnv.user(), TestDatabaseEnv.password(), 10);
        Database.migrate(ds);
    }

    @AfterAll
    static void closePool() {
        if (ds != null) {
            ds.close();
        }
    }

    @Override
    protected LearnerRegistry createRegistry() {
        exec("TRUNCATE registrations, offerings, learners");
        return new PostgresLearnerDirectory(ds);
    }

    @Override
    protected CourseOfferingService createService(int capacity) {
        exec("DELETE FROM registrations WHERE offering_id = 'CS201'");
        exec("DELETE FROM offerings WHERE offering_id = 'CS201'");
        return new PostgresCourseOfferingService(ds, new OfferingConfig("CS201", capacity, Set.of(PREREQ)),
                (PostgresLearnerDirectory) directory);
    }

    private static void exec(String sql) {
        try (Connection c = ds.getConnection(); Statement st = c.createStatement()) {
            st.execute(sql);
        } catch (SQLException e) {
            throw new IllegalStateException(e);
        }
    }
}
