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
 * {@link PostgresCourseOfferingServiceTest}, enabled only when TEST_DATABASE_URL is set (for example via
 * {@code docker compose --profile test run --rm tests}). Truncates every table before each try: point it at a
 * scratch database.
 *
 * <p>Shrinking is OFF here. jqwik's default BOUNDED shrinking runs on a pool thread that keeps going after its
 * 10-second timeout, so it would truncate and write the shared database while the next property runs. FULL
 * shrinking against a database can run for very long (one local experiment ran out of heap after 45 minutes). A
 * failure still reports its seed and original sample; replay that seed locally with FULL shrinking to minimise it.
 */
@PropertyDefaults(tries = 100, shrinking = ShrinkingMode.OFF)
@AddLifecycleHook(PostgresCourseOfferingServiceProperties.RequiresTestDatabase.class)
class PostgresCourseOfferingServiceProperties extends CourseOfferingServiceProperties {
    private static HikariDataSource ds;

    @BeforeContainer
    static void openPool() {
        ds = Database.createPool(System.getenv("TEST_DATABASE_URL"),
                System.getenv().getOrDefault("TEST_DATABASE_USER", "waitlist"),
                System.getenv().getOrDefault("TEST_DATABASE_PASSWORD", "waitlist"), 10);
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

    /** jqwik's counterpart of {@code @EnabledIfEnvironmentVariable(named = "TEST_DATABASE_URL", matches = ".+")}. */
    public static class RequiresTestDatabase implements SkipExecutionHook {
        @Override
        public SkipResult shouldBeSkipped(LifecycleContext context) {
            String url = System.getenv("TEST_DATABASE_URL");
            return url == null || url.isEmpty()
                    ? SkipResult.skip("TEST_DATABASE_URL is not set")
                    : SkipResult.doNotSkip();
        }
    }
}
