package com.assessment.waitlist.persistence;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.assessment.waitlist.api.CourseOfferingService;
import com.assessment.waitlist.api.LearnerRegistry;
import com.assessment.waitlist.model.DropResult;
import com.assessment.waitlist.model.DropStatus;
import com.assessment.waitlist.model.OfferingConfig;
import com.assessment.waitlist.service.CourseOfferingServiceTest;
import com.zaxxer.hikari.HikariDataSource;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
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

    /**
     * Rows stored before O6 with an id that is now invalid: the API refuses them, promotion is unchanged, and the
     * documented SQL (architecture.md, "Ids stored before O6") finds and renames them so they can be dropped.
     */
    @Test
    void idsStoredBeforeTheControlCharacterRuleCanBeFoundRenamedAndDropped() {
        eligible("s1", "s2");
        CourseOfferingService svc = createService(1);
        svc.enroll("s1");
        exec("INSERT INTO learners (learner_id, completed_courses) VALUES (E'a\\nb', '{CS101}')");
        exec("INSERT INTO registrations (offering_id, learner_id, state) VALUES ('CS201', E'a\\nb', 'WAITLISTED')");
        svc.enroll("s2");
        assertEquals(Optional.empty(), ((PostgresLearnerDirectory) directory).findLearner("a\nb"));

        assertEquals(DropStatus.INVALID_REQUEST, svc.drop("a\nb").status());
        assertEquals(Optional.of("a\nb"), svc.drop("s1").promotedLearnerId()); // still promoted in FIFO order

        assertEquals(1, count("SELECT count(*) FROM registrations WHERE learner_id ~ "
                + "'[\\u0001-\\u001F\\u007F-\\u009F]|^[\\u0020\\u00A0\\u1680\\u2000-\\u200A\\u2028\\u2029\\u202F\\u205F\\u3000]"
                + "|[\\u0020\\u00A0\\u1680\\u2000-\\u200A\\u2028\\u2029\\u202F\\u205F\\u3000]$'"));
        exec("UPDATE registrations SET learner_id = 'legacy-1' WHERE learner_id = E'a\\nb'");
        exec("UPDATE learners SET learner_id = 'legacy-1' WHERE learner_id = E'a\\nb'");

        DropResult dropped = svc.drop("legacy-1");
        assertEquals(DropStatus.DROPPED, dropped.status());
        assertEquals(Optional.of("s2"), dropped.promotedLearnerId());
        assertEquals(List.of("s2"), svc.getSnapshot().enrolledIds());
    }

    private static int count(String sql) {
        try (Connection c = ds.getConnection(); Statement st = c.createStatement(); ResultSet rs = st.executeQuery(sql)) {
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
