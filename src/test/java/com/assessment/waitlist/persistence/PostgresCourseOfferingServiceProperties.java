package com.assessment.waitlist.persistence;

import com.assessment.waitlist.api.CourseOfferingService;
import com.assessment.waitlist.api.LearnerRegistry;
import com.assessment.waitlist.model.OfferingConfig;
import com.assessment.waitlist.service.CourseOfferingServiceProperties;
import com.zaxxer.hikari.HikariDataSource;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import net.jqwik.api.PropertyDefaults;
import net.jqwik.api.ShrinkingMode;
import net.jqwik.api.lifecycle.AddLifecycleHook;
import net.jqwik.api.lifecycle.AfterContainer;
import net.jqwik.api.lifecycle.BeforeContainer;
import net.jqwik.api.lifecycle.BeforeTry;
import net.jqwik.api.lifecycle.LifecycleContext;
import net.jqwik.api.lifecycle.SkipExecutionHook;

/**
 * The shared properties against PostgreSQL: 100 tries each (test-strategy 6.2). Like
 * {@link PostgresCourseOfferingServiceTest}, enabled only when a test database is available:
 * TEST_DATABASE_URL (for example via {@code docker compose --profile test run --rm tests}) or Testcontainers. Truncates every table before each try: point it at a
 * scratch database.
 *
 * <p>Shrinking is OFF here. In jqwik 1.10.2 the default BOUNDED shrinking (PropertyShrinker.withTimeout) runs in a
 * CompletableFuture and, on timeout, sets a volatile {@code shrinkingInterrupted} flag. The background thread only
 * stops at its next shrink step, and the step already running (up to about 60 database actions) can still overlap
 * the next property's {@code @BeforeTry} truncate and write to the shared database. FULL shrinking against a
 * database can run for very long (one local experiment ran out of heap after 45 minutes). A failure still reports
 * its seed and original sample; replay that seed locally with FULL shrinking to minimise it.
 */
@PropertyDefaults(tries = 100, shrinking = ShrinkingMode.OFF)
@AddLifecycleHook(PostgresCourseOfferingServiceProperties.RequiresTestDatabase.class)
class PostgresCourseOfferingServiceProperties extends CourseOfferingServiceProperties {
    private static HikariDataSource ds;

    @BeforeContainer
    static void openPool() {
        ds = Database.createPool(TestDatabaseEnv.url(),
                TestDatabaseEnv.user(), TestDatabaseEnv.password(), 10);
        Database.migrate(ds);
    }

    @AfterContainer
    static void closePool() {
        if (ds != null) {
            ds.close();
        }
    }

    @BeforeTry
    void truncate() {
        try (Connection c = ds.getConnection(); Statement st = c.createStatement()) {
            st.execute("TRUNCATE registrations, offerings, learners");
        } catch (SQLException e) {
            throw new IllegalStateException(e);
        }
    }

    @Override
    protected LearnerRegistry newRegistry() {
        return new PostgresLearnerDirectory(ds);
    }

    @Override
    protected CourseOfferingService newService(OfferingConfig config, LearnerRegistry registry) {
        return new PostgresCourseOfferingService(ds, config, (PostgresLearnerDirectory) registry);
    }

    /** jqwik's counterpart of {@link TestDatabaseEnv.Condition}: skipped, with the reason, without a database. */
    public static class RequiresTestDatabase implements SkipExecutionHook {
        @Override
        public SkipResult shouldBeSkipped(LifecycleContext context) {
            return TestDatabaseEnv.skipReason().map(SkipResult::skip).orElseGet(SkipResult::doNotSkip);
        }
    }
}
