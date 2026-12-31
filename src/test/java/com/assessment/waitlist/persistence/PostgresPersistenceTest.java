package com.assessment.waitlist.persistence;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.assessment.waitlist.api.CourseOfferingService;
import com.assessment.waitlist.api.LearnerRegistry;
import com.assessment.waitlist.logging.JsonLogging;
import com.assessment.waitlist.model.CapacityResult;
import com.assessment.waitlist.model.CapacityStatus;
import com.assessment.waitlist.model.DropResult;
import com.assessment.waitlist.model.DropStatus;
import com.assessment.waitlist.model.EnrollResult;
import com.assessment.waitlist.model.EnrollStatus;
import com.assessment.waitlist.model.Learner;
import com.assessment.waitlist.model.OfferingConfig;
import com.assessment.waitlist.model.OfferingSnapshot;
import com.assessment.waitlist.service.CourseOfferingServiceTest;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.SQLFeatureNotSupportedException;
import java.sql.Statement;
import java.sql.Types;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.IntFunction;
import java.util.logging.Handler;
import java.util.logging.Logger;
import java.util.stream.IntStream;
import javax.sql.DataSource;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.function.Executable;
import org.postgresql.util.PSQLException;

/**
 * PostgreSQL-specific integration tests (test-strategy 6.3): restart persistence, definition drift, migration,
 * two service instances over one database, store unavailable, and the primary-key backstop.
 *
 * <p>Enabled like {@link PostgresCourseOfferingServiceTest}: against TEST_DATABASE_URL (for example from
 * {@code docker compose --profile test run --rm tests}) or a Testcontainers PostgreSQL, else skipped with a message. The tables are truncated before and after every test, and
 * every pool a test opens is closed after it, so the next test class starts from an empty database. Migration
 * tests use a throwaway schema (dropped afterwards) so they start from a truly empty catalog.
 */
@ExtendWith(TestDatabaseEnv.Condition.class)
class PostgresPersistenceTest {
    private static String url() {
        return TestDatabaseEnv.url();
    }

    private static String user() {
        return TestDatabaseEnv.user();
    }

    private static String password() {
        return TestDatabaseEnv.password();
    }

    private static final String OFFERING = "PG301";
    private static final String PREREQ = "CS101";
    private static final OfferingConfig CONFIG = new OfferingConfig(OFFERING, 3, Set.of(PREREQ));
    private static final Set<String> SCHEMA_OBJECTS = Set.of("offerings", "offerings_pkey", "learners",
            "learners_pkey", "registrations", "registrations_pkey", "registration_seq", "idx_registrations_queue",
            "flyway_schema_history", "flyway_schema_history_pk", "flyway_schema_history_s_idx",
            "idempotency_keys", "idempotency_keys_pkey", "idx_idempotency_keys_created");
    private static final int ROUNDS_OF_CONCURRENT_MIGRATION = 10;
    private static final int BURST_ROUNDS = 5;
    /**
     * Connections per instance in the two-instance bursts. Budget: testdb keeps PostgreSQL's default
     * max_connections = 100, and this class holds at most 2 (admin) + 2 x 12 (the two instances) = 26 at once;
     * other pools (migration rounds: 4, closed each round) are closed before the next test. Twelve warm connections
     * per instance let up to 24 transactions queue on the offering row lock at once. A worker that finds its pool
     * busy waits for a connection (bounded by the 10 s pool timeout); that changes timing, not what is asserted.
     */
    private static final int BURST_POOL_SIZE = 12;

    /** Small pool owned by the class, used only for set-up, truncation and catalog queries. */
    private static HikariDataSource admin;

    private final List<HikariDataSource> pools = new ArrayList<>();
    private final List<String> schemas = new ArrayList<>();

    @BeforeAll
    static void openAdminPool() {
        admin = Database.createPool(url(), user(), password(), 2);
        Database.migrate(admin);
    }

    @AfterAll
    static void closeAdminPool() {
        if (admin != null) {
            admin.close();
        }
    }

    @BeforeEach
    void startEmpty() {
        exec("TRUNCATE registrations, offerings, learners");
    }

    @AfterEach
    void cleanUp() {
        pools.forEach(HikariDataSource::close);
        pools.clear();
        for (String schema : schemas) {
            exec("DROP SCHEMA IF EXISTS " + schema + " CASCADE");
        }
        schemas.clear();
        exec("TRUNCATE registrations, offerings, learners");
    }

    // ---- Restart persistence ----

    @Test
    void stateAndQueueOrderSurviveRestartAndDropThenPromotesFirstEligibleWaitlistedLearner() {
        HikariDataSource poolA = openPool(url(), 4);
        Database.migrate(poolA);
        PostgresLearnerDirectory directoryA = new PostgresLearnerDirectory(poolA);
        PostgresCourseOfferingService serviceA = new PostgresCourseOfferingService(poolA, CONFIG, directoryA);
        for (String id : List.of("e1", "e2", "e3", "w1", "w2")) {
            directoryA.registerLearner(id, Set.of(PREREQ));
        }
        for (String id : List.of("e1", "e2", "e3")) {
            assertEquals(EnrollStatus.ENROLLED, serviceA.enroll(id).status());
        }
        assertEquals(Optional.of(1), serviceA.enroll("w1").waitlistPosition());
        assertEquals(Optional.of(2), serviceA.enroll("w2").waitlistPosition());
        directoryA.updateCompletedCourses("w1", Set.of()); // front of the queue loses eligibility before the restart
        OfferingSnapshot before = serviceA.getSnapshot();
        assertEquals(List.of("e1", "e2", "e3"), before.enrolledIds());
        assertEquals(List.of("w1", "w2"), before.waitlistIds());

        poolA.close(); // instance A stops: nothing of it survives in this JVM except the database
        assertTrue(poolA.isClosed());

        HikariDataSource poolB = openPool(url(), 4);
        Database.migrate(poolB);
        PostgresLearnerDirectory directoryB = new PostgresLearnerDirectory(poolB);
        PostgresCourseOfferingService serviceB = new PostgresCourseOfferingService(poolB, CONFIG, directoryB);
        assertEquals(before, serviceB.getSnapshot());
        assertEquals(Optional.of(new Learner("w1", Set.of())), directoryB.findLearner("w1"));

        DropResult drop = serviceB.drop("e2");
        assertEquals(DropStatus.DROPPED, drop.status());
        assertEquals(Optional.of("w2"), drop.promotedLearnerId());
        assertEquals(List.of("w1"), drop.skippedLearnerIds());
        OfferingSnapshot after = serviceB.getSnapshot();
        assertEquals(List.of("e1", "e3", "w2"), after.enrolledIds());
        assertEquals(List.of("w1"), after.waitlistIds()); // skipped, but keeps its place
        SharedAssertions.invariants(after);
    }

    // ---- Definition drift ----

    /** An admin can change the capacity at run time, so a restart keeps the stored capacity, not the configured one. */
    @Test
    void startupKeepsTheStoredCapacityWhenItDiffersFromConfiguration() throws SQLException {
        HikariDataSource ds = openPool(url(), 4);
        PostgresLearnerDirectory directory = new PostgresLearnerDirectory(ds);
        PostgresCourseOfferingService running = new PostgresCourseOfferingService(ds, CONFIG, directory);
        directory.registerLearner("e1", Set.of(PREREQ));
        running.enroll("e1");
        assertEquals(CapacityStatus.CHANGED, running.changeCapacity(7).status());

        PostgresCourseOfferingService restarted = new PostgresCourseOfferingService(ds, CONFIG, directory);
        assertEquals(7, restarted.getSnapshot().capacity());
        assertEquals(7, restarted.getSummary().capacity());
        assertEquals(List.of("e1"), restarted.getSnapshot().enrolledIds());
    }

    /** A second node sees a capacity change at once: every operation reads the capacity under the row lock. */
    @Test
    void aCapacityChangeOnOneInstanceIsUsedByAnother() throws SQLException {
        HikariDataSource ds = openPool(url(), 4);
        PostgresLearnerDirectory directory = new PostgresLearnerDirectory(ds);
        PostgresCourseOfferingService one = new PostgresCourseOfferingService(ds, CONFIG, directory);
        PostgresCourseOfferingService two = new PostgresCourseOfferingService(ds, CONFIG, directory);
        for (String id : List.of("e1", "e2", "e3", "w1")) {
            directory.registerLearner(id, Set.of(PREREQ));
            one.enroll(id);
        }
        assertEquals(List.of("w1"), two.getSnapshot().waitlistIds());
        CapacityResult r = one.changeCapacity(4);
        assertEquals(List.of("w1"), r.promotedLearnerIds());
        directory.registerLearner("late", Set.of(PREREQ));
        assertEquals(EnrollStatus.WAITLISTED, two.enroll("late").status());
        SharedAssertions.invariants(two.getSnapshot());
    }

    @Test
    void startupRefusesWhenStoredPrerequisitesDifferFromConfiguration() throws SQLException {
        assertDriftRefused(new OfferingConfig(OFFERING, 3, Set.of(PREREQ, "CS102")));
        assertDriftRefused(new OfferingConfig(OFFERING, 3, Set.of()));
    }

    /** Drift is a configuration error, not a persistence failure, so it is not an OfferingStoreException. */
    @Test
    void definitionDriftFailsWithIllegalStateException() throws SQLException {
        assertEquals(IllegalStateException.class,
                assertDriftRefused(new OfferingConfig(OFFERING, 3, Set.of())).getClass());
        assertEquals(IllegalStateException.class,
                assertDriftRefused(new OfferingConfig(OFFERING, 3, Set.of(PREREQ, "CS102"))).getClass());
    }

    /** Starts with CONFIG, then with {@code drifted}: the second start must fail and change nothing. */
    private IllegalStateException assertDriftRefused(OfferingConfig drifted) throws SQLException {
        HikariDataSource ds = openPool(url(), 4);
        PostgresLearnerDirectory directory = new PostgresLearnerDirectory(ds);
        PostgresCourseOfferingService running = new PostgresCourseOfferingService(ds, CONFIG, directory);
        directory.registerLearner("e1", Set.of(PREREQ));
        running.enroll("e1");
        OfferingSnapshot before = running.getSnapshot();

        IllegalStateException refused = assertThrows(IllegalStateException.class,
                () -> new PostgresCourseOfferingService(ds, drifted, directory));
        assertNotNull(refused.getMessage());
        assertTrue(refused.getMessage().contains(OFFERING), "message must name the offering");
        assertNoCredentials(refused, password(), url());

        try (Connection c = admin.getConnection(); PreparedStatement ps = c.prepareStatement(
                "SELECT capacity, prerequisites FROM offerings WHERE offering_id = ?")) {
            ps.setString(1, OFFERING);
            try (ResultSet rs = ps.executeQuery()) {
                assertTrue(rs.next());
                assertEquals(CONFIG.capacity(), rs.getInt(1), "stored capacity must be unchanged");
                assertEquals(CONFIG.prerequisites(), PostgresLearnerDirectory.toSet(rs.getArray(2)),
                        "stored prerequisites must be unchanged");
            }
        }
        assertEquals(before, running.getSnapshot());
        return refused;
    }

    // ---- Migration ----

    @Test
    void migrationOnEmptySchemaCreatesTheSchemaAndASecondRunIsANoOp() throws SQLException {
        String schema = freshSchema("t04_migrate_twice");
        HikariDataSource ds = openPool(schemaUrl(schema), 2);

        Database.migrate(ds);
        Map<String, Long> catalog = catalog(schema);
        assertEquals(SCHEMA_OBJECTS, catalog.keySet());
        PostgresLearnerDirectory directory = new PostgresLearnerDirectory(ds);
        PostgresCourseOfferingService service = new PostgresCourseOfferingService(ds, CONFIG, directory);
        for (String id : List.of("a", "b", "c", "d")) {
            directory.registerLearner(id, Set.of(PREREQ));
            service.enroll(id);
        }
        OfferingSnapshot before = service.getSnapshot();
        long sequenceBefore = sequenceLastValue(ds);

        Database.migrate(ds);

        assertEquals(catalog, catalog(schema), "same objects with the same oids: nothing dropped or recreated");
        assertEquals(before, service.getSnapshot());
        assertEquals(List.of("d"), before.waitlistIds());
        assertEquals(sequenceBefore, sequenceLastValue(ds), "registration_seq must not be reset");
    }

    @Test
    void fourConcurrentMigrationsOfAnEmptySchemaAllSucceed() throws Exception {
        // Several rounds, each on its own empty schema: a DDL race without the advisory lock does not fail every
        // time, so repeating the 4-thread race makes a missing lock much more likely to show.
        for (int round = 0; round < ROUNDS_OF_CONCURRENT_MIGRATION; round++) {
            String schema = freshSchema("t04_migrate_concurrent_" + round);
            HikariDataSource ds = openPool(schemaUrl(schema), 4);

            List<Boolean> done = race(4, i -> () -> {
                Database.migrate(ds);
                return true;
            });

            assertEquals(List.of(true, true, true, true), done);
            assertEquals(SCHEMA_OBJECTS, catalog(schema).keySet());
            PostgresLearnerDirectory directory = new PostgresLearnerDirectory(ds);
            PostgresCourseOfferingService service = new PostgresCourseOfferingService(ds, CONFIG, directory);
            directory.registerLearner("a", Set.of(PREREQ));
            assertEquals(EnrollStatus.ENROLLED, service.enroll("a").status());
            ds.close(); // keep the connection count flat across rounds (cleanUp closes it again harmlessly)
        }
    }

    @Test
    void preFlywayDatabaseIsBaselinedAndUpgradedWithoutLosingData() throws Exception {
        String schema = freshSchema("h204_pre_flyway");
        HikariDataSource ds = openPool(schemaUrl(schema), 1);
        createPreFlywayDatabase(ds);

        Database.migrate(ds);
        Database.migrate(ds);

        assertEquals(List.of("0", "1", "2", "3"), appliedVersions(ds));
        assertEquals(SCHEMA_OBJECTS, catalog(schema).keySet());
        assertAuditColumns(ds);
        PostgresLearnerDirectory directory = new PostgresLearnerDirectory(ds);
        PostgresCourseOfferingService service = new PostgresCourseOfferingService(ds, CONFIG, directory);
        OfferingSnapshot snapshot = service.getSnapshot();
        assertEquals(OLD_ENROLLED, snapshot.enrolledIds());
        assertEquals(OLD_WAITING, snapshot.waitlistIds());

        directory.registerLearner("new", Set.of(PREREQ));
        assertEquals(EnrollStatus.WAITLISTED, service.enroll("new").status());

        List<String> queue = new ArrayList<>(OLD_WAITING);
        queue.add("new");
        assertEquals(queue, service.getSnapshot().waitlistIds());
        assertEquals(queue, waitlistInSequenceOrder(ds), "the sequence continues after the old rows");
    }

    private static List<String> waitlistInSequenceOrder(DataSource ds) throws SQLException {
        List<String> ids = new ArrayList<>();
        try (Connection c = ds.getConnection(); Statement st = c.createStatement(); ResultSet rs = st.executeQuery(
                "SELECT learner_id FROM registrations WHERE state = 'WAITLISTED' ORDER BY queue_seq")) {
            while (rs.next()) {
                ids.add(rs.getString(1));
            }
        }
        return ids;
    }

    @Test
    void freshDatabaseAppliesAllVersionsAndHasAuditColumns() throws SQLException {
        String schema = freshSchema("h204_fresh");
        HikariDataSource ds = openPool(schemaUrl(schema), 1);

        Database.migrate(ds);

        assertEquals(List.of("1", "2", "3"), appliedVersions(ds));
        assertAuditColumns(ds);
    }

    @Test
    void fourConcurrentMigrationsOfAPreFlywayDatabaseAllSucceed() throws Exception {
        for (int round = 0; round < ROUNDS_OF_CONCURRENT_MIGRATION; round++) {
            String schema = freshSchema("h204_pre_flyway_concurrent_" + round);
            HikariDataSource ds = openPool(schemaUrl(schema), 1);
            createPreFlywayDatabase(ds);

            // Worker 0 is an instance of the previous version starting at the same time.
            List<Boolean> done = race(4, i -> () -> {
                if (i == 0) {
                    startPreFlywayInstance(schemaUrl(schema));
                } else {
                    Database.migrate(ds);
                }
                return true;
            });

            assertEquals(List.of(true, true, true, true), done);
            assertEquals(List.of("0", "1", "2", "3"), appliedVersions(ds));
            ds.close();
        }
    }

    @Test
    void migrationUnderTheProductionLoggingSetupNeverLogsTheJdbcUrl() throws SQLException {
        String schema = freshSchema("h204_log_secrets");
        String canary = "canary-" + UUID.randomUUID();
        HikariDataSource ds = openPool(schemaUrl(schema) + "&sslpassword=" + canary, 1);
        Logger root = Logger.getLogger("");
        List<Handler> before = List.of(root.getHandlers());
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        JsonLogging.install(out);
        try {
            Database.migrate(ds);
        } finally {
            for (Handler h : root.getHandlers()) {
                root.removeHandler(h);
            }
            before.forEach(root::addHandler);
        }

        String logged = out.toString(StandardCharsets.UTF_8);
        assertTrue(logged.contains("Schema migrations applied: 3"), "the handler must see the migration");
        assertFalse(logged.contains("jdbc:"), "the JDBC URL must not be logged");
        assertFalse(logged.contains(canary), "no parameter of the JDBC URL must be logged");
    }

    private static final List<String> OLD_ENROLLED = List.of("old-e1", "old-e2", "old-e3");
    private static final List<String> OLD_WAITING = List.of("old-w1", "old-w2", "old-w3");

    /** The schema as the pre-Flyway service created it (a frozen copy of its schema.sql). */
    private static String preFlywaySchema() throws Exception {
        try (InputStream in = PostgresPersistenceTest.class.getResourceAsStream("/db/pre-flyway-schema.sql")) {
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    /** What the previous version did at start-up: its script in one transaction, under the same advisory lock. */
    private static void startPreFlywayInstance(String jdbcUrl) throws Exception {
        try (Connection c = DriverManager.getConnection(jdbcUrl, user(), password());
                Statement st = c.createStatement()) {
            c.setAutoCommit(false);
            st.execute("SELECT pg_advisory_xact_lock(727001)");
            st.execute(preFlywaySchema());
            c.commit();
        }
    }

    /** A pre-Flyway database with a full offering and three learners waiting, in order. */
    private static void createPreFlywayDatabase(DataSource ds) throws Exception {
        String sql = preFlywaySchema();
        try (Connection c = ds.getConnection(); Statement st = c.createStatement()) {
            st.execute(sql);
        }
        try (Connection c = ds.getConnection();
                PreparedStatement offering = c.prepareStatement("INSERT INTO offerings VALUES (?, ?, ?)");
                PreparedStatement registration = c.prepareStatement(
                        "INSERT INTO registrations (offering_id, learner_id, state, enrolled_seq) VALUES (?, ?, ?, ?)")) {
            offering.setString(1, CONFIG.offeringId());
            offering.setInt(2, CONFIG.capacity());
            offering.setArray(3, c.createArrayOf("text", new String[] {PREREQ}));
            offering.executeUpdate();

            registration.setString(1, CONFIG.offeringId());
            long seq = 0;
            for (String id : OLD_ENROLLED) {
                registration.setString(2, id);
                registration.setString(3, "ENROLLED");
                registration.setLong(4, ++seq);
                registration.executeUpdate();
            }
            for (String id : OLD_WAITING) {
                registration.setString(2, id);
                registration.setString(3, "WAITLISTED");
                registration.setNull(4, Types.BIGINT);
                registration.executeUpdate();
            }
        }
    }

    private static List<String> appliedVersions(DataSource ds) throws SQLException {
        List<String> versions = new ArrayList<>();
        try (Connection c = ds.getConnection(); Statement st = c.createStatement(); ResultSet rs = st.executeQuery(
                "SELECT version FROM flyway_schema_history WHERE success AND version IS NOT NULL "
                        + "ORDER BY installed_rank")) {
            while (rs.next()) {
                versions.add(rs.getString(1));
            }
        }
        return versions;
    }

    /** Every table has both audit columns, NOT NULL with a default, so existing rows are filled too. */
    private static void assertAuditColumns(DataSource ds) throws SQLException {
        try (Connection c = ds.getConnection(); Statement st = c.createStatement(); ResultSet rs = st.executeQuery(
                "SELECT count(*) FROM information_schema.columns WHERE table_schema = current_schema() "
                        + "AND table_name IN ('offerings', 'learners', 'registrations', 'idempotency_keys') "
                        + "AND column_name IN ('created_at', 'updated_at') "
                        + "AND is_nullable = 'NO' AND column_default IS NOT NULL")) {
            assertTrue(rs.next());
            assertEquals(8, rs.getInt(1));
        }
    }

    // ---- Two instances over one database ----

    @Test
    void twoInstancesEnrollBurstFillsExactlyTheSeatsAndGivesUniqueWaitlistPositions() throws Exception {
        int threads = 20;
        Instance[] instances = twoInstances(new OfferingConfig(OFFERING, 5, Set.of(PREREQ)));
        for (int round = 0; round < BURST_ROUNDS; round++) {
            resetRegistrationsAndLearners();
            for (int i = 0; i < threads; i++) {
                instances[0].directory().registerLearner("b" + i, Set.of(PREREQ));
            }

            List<EnrollResult> results = race(threads, i -> () -> instances[i % 2].service().enroll("b" + i));

            Set<String> enrolled = new HashSet<>();
            List<EnrollResult> waitlisted = new ArrayList<>();
            for (EnrollResult r : results) {
                if (r.status() == EnrollStatus.ENROLLED) {
                    enrolled.add(r.learnerId());
                } else if (r.status() == EnrollStatus.WAITLISTED) {
                    waitlisted.add(r);
                }
            }
            assertEquals(5, enrolled.size(), "round " + round);
            assertEquals(15, waitlisted.size(), "round " + round);
            List<Integer> positions =
                    waitlisted.stream().map(r -> r.waitlistPosition().orElseThrow()).sorted().toList();
            assertEquals(IntStream.rangeClosed(1, 15).boxed().toList(), positions, "round " + round);

            OfferingSnapshot s = instances[1].service().getSnapshot();
            assertEquals(s, instances[0].service().getSnapshot());
            SharedAssertions.invariants(s);
            assertEquals(enrolled, Set.copyOf(s.enrolledIds()));
            for (EnrollResult r : waitlisted) {
                assertEquals(r.learnerId(), s.waitlistIds().get(r.waitlistPosition().orElseThrow() - 1),
                        "the position reported to the caller is the learner's place in the stored queue");
            }
        }
    }

    @Test
    void twoInstancesMixedBurstKeepsInvariantsAndLeavesNoSeatOpenWhileAnEligibleLearnerWaits() throws Exception {
        Instance[] instances = twoInstances(new OfferingConfig(OFFERING, 5, Set.of(PREREQ)));
        for (int round = 0; round < BURST_ROUNDS; round++) {
            resetRegistrationsAndLearners();
            mixedBurstRound(instances, "round " + round);
        }
    }

    /**
     * One round of the mixed burst, in two racing phases. Every worker sends its operation to one instance and
     * then reads a snapshot through the other, checking the invariants and the open-seat rule at that point.
     */
    private void mixedBurstRound(Instance[] instances, String round) throws Exception {
        PostgresLearnerDirectory directory = instances[0].directory();
        CourseOfferingService seeder = instances[0].service();
        // Seed, in order: e0..e4 enrolled; waitlist x, w0, w1, w2. Then x loses eligibility (skip-and-retain case).
        for (int i = 0; i < 5; i++) {
            directory.registerLearner("e" + i, Set.of(PREREQ));
            assertEquals(EnrollStatus.ENROLLED, seeder.enroll("e" + i).status());
        }
        for (String id : List.of("x", "w0", "w1", "w2")) {
            directory.registerLearner(id, Set.of(PREREQ));
            assertEquals(EnrollStatus.WAITLISTED, seeder.enroll(id).status());
        }
        directory.updateCompletedCourses("x", Set.of());
        Set<String> ineligible = Set.of("x");
        List<String> newcomers = IntStream.range(0, 20).mapToObj(i -> "n" + i).toList();
        List<String> lateComers = IntStream.range(0, 6).mapToObj(i -> "m" + i).toList();
        for (String id : newcomers) {
            directory.registerLearner(id, Set.of(PREREQ));
        }
        for (String id : lateComers) {
            directory.registerLearner(id, Set.of(PREREQ));
        }

        // Phase 1 (26 workers): five enrolled drops free five seats, but only w1 and w2 are certain to want one
        // (w0 drops concurrently), so newcomers n0..n19 race the drops for the other seats.
        List<Op> phase1 = new ArrayList<>();
        for (int i = 0; i < 5; i++) {
            phase1.add(new Op("e" + i, true));
        }
        phase1.add(new Op("w0", true));
        newcomers.forEach(id -> phase1.add(new Op(id, false)));
        List<Object> results1 = race(phase1.size(), i -> () -> apply(instances, i, phase1.get(i), ineligible));

        Set<String> seatedByEnroll = new HashSet<>();
        List<String> promoted1 = new ArrayList<>();
        for (int i = 0; i < phase1.size(); i++) {
            String id = phase1.get(i).learnerId();
            if (results1.get(i) instanceof DropResult d) {
                if (id.equals("w0")) { // dropped from the waitlist, or after being promoted
                    assertTrue(d.status() == DropStatus.DROPPED || d.status() == DropStatus.REMOVED_FROM_WAITLIST,
                            round + " w0: " + d.status());
                } else { // only this worker touches an initially enrolled learner
                    assertEquals(DropStatus.DROPPED, d.status(), round + " " + id);
                }
                d.promotedLearnerId().ifPresent(promoted1::add);
            } else {
                EnrollStatus st = ((EnrollResult) results1.get(i)).status();
                assertTrue(st == EnrollStatus.ENROLLED || st == EnrollStatus.WAITLISTED, round + " " + id + ": " + st);
                if (st == EnrollStatus.ENROLLED) {
                    seatedByEnroll.add(id);
                }
            }
        }
        assertEquals(promoted1.size(), new HashSet<>(promoted1).size(), round + ": promoted twice: " + promoted1);
        assertFalse(promoted1.contains("x"), round + ": an ineligible learner was promoted");

        OfferingSnapshot s1 = instances[1].service().getSnapshot();
        assertEquals(s1, instances[0].service().getSnapshot());
        assertConsistent(s1, ineligible);
        Set<String> present1 = new HashSet<>(s1.enrolledIds());
        present1.addAll(s1.waitlistIds());
        Set<String> expectedPresent1 = new HashSet<>(newcomers);
        expectedPresent1.addAll(List.of("x", "w1", "w2"));
        assertEquals(expectedPresent1, present1, round + ": a registration was lost or resurrected");
        assertEquals(5, s1.enrolledIds().size(), round);
        // FIFO: w1 and w2 queued ahead of every newcomer, so they hold seats before any newcomer does.
        assertTrue(s1.enrolledIds().containsAll(List.of("w1", "w2")), round + ": " + s1.enrolledIds());
        List<String> seatedNewcomers = s1.enrolledIds().stream().filter(id -> id.startsWith("n")).toList();
        assertEquals(3, seatedNewcomers.size(), round + ": " + s1.enrolledIds());
        Set<String> expectedSeated = new HashSet<>(seatedByEnroll);
        promoted1.stream().filter(id -> id.startsWith("n")).forEach(expectedSeated::add);
        assertEquals(expectedSeated, Set.copyOf(seatedNewcomers), round + ": reported seats differ from stored seats");
        assertEquals("x", s1.waitlistIds().get(0), round + ": skipped learner must keep the head of the queue");

        // Phase 2 (11 workers): the three seated newcomers drop (each must promote, since 17 eligible learners
        // wait), the two learners at the tail of the queue drop, and six late comers enroll.
        List<String> waitlist1 = s1.waitlistIds();
        List<String> tail = waitlist1.subList(waitlist1.size() - 2, waitlist1.size());
        List<Op> phase2 = new ArrayList<>();
        seatedNewcomers.forEach(id -> phase2.add(new Op(id, true)));
        tail.forEach(id -> phase2.add(new Op(id, true)));
        lateComers.forEach(id -> phase2.add(new Op(id, false)));
        List<Object> results2 = race(phase2.size(), i -> () -> apply(instances, i, phase2.get(i), ineligible));

        Set<String> promoted2 = new HashSet<>();
        for (int i = 0; i < phase2.size(); i++) {
            String id = phase2.get(i).learnerId();
            if (results2.get(i) instanceof DropResult d) {
                if (seatedNewcomers.contains(id)) {
                    assertEquals(DropStatus.DROPPED, d.status(), round + " " + id);
                    assertTrue(d.promotedLearnerId().isPresent(), round + ": enrolled drop did not promote: " + id);
                    assertTrue(promoted2.add(d.promotedLearnerId().get()), round + ": promoted twice");
                } else {
                    assertEquals(DropStatus.REMOVED_FROM_WAITLIST, d.status(), round + " " + id);
                    assertTrue(d.promotedLearnerId().isEmpty(), round + ": a waitlist drop promoted");
                }
            } else {
                // Every drop promotes inside its own transaction, so no enroll on either instance ever sees a seat.
                assertEquals(EnrollStatus.WAITLISTED, ((EnrollResult) results2.get(i)).status(), round + " " + id);
            }
        }
        List<String> eligibleQueue1 = waitlist1.stream().filter(id -> !ineligible.contains(id)).toList();
        assertEquals(Set.copyOf(eligibleQueue1.subList(0, 3)), promoted2,
                round + ": promotions across instances must take the earliest eligible learners");

        OfferingSnapshot s2 = instances[0].service().getSnapshot();
        assertEquals(s2, instances[1].service().getSnapshot());
        assertConsistent(s2, ineligible);
        Set<String> expectedEnrolled2 = new HashSet<>(s1.enrolledIds());
        seatedNewcomers.forEach(expectedEnrolled2::remove);
        expectedEnrolled2.addAll(promoted2);
        assertEquals(expectedEnrolled2, Set.copyOf(s2.enrolledIds()), round);
        List<String> expectedQueuePrefix = new ArrayList<>(waitlist1);
        expectedQueuePrefix.removeAll(promoted2);
        expectedQueuePrefix.removeAll(tail);
        assertEquals(expectedQueuePrefix, s2.waitlistIds().subList(0, expectedQueuePrefix.size()),
                round + ": queue order changed");
        assertEquals(Set.copyOf(lateComers),
                Set.copyOf(s2.waitlistIds().subList(expectedQueuePrefix.size(), s2.waitlistIds().size())),
                round + ": late comers must join the tail");
    }

    private record Op(String learnerId, boolean drop) {}

    /** Runs one operation on instance {@code worker % 2}, then checks a snapshot read through the other one. */
    private static Object apply(Instance[] instances, int worker, Op op, Set<String> ineligible) {
        CourseOfferingService target = instances[worker % 2].service();
        Object result = op.drop() ? target.drop(op.learnerId()) : target.enroll(op.learnerId());
        assertConsistent(instances[(worker + 1) % 2].service().getSnapshot(), ineligible);
        return result;
    }

    /**
     * The shared invariants, plus: a seat may be open only while nobody eligible waits. Eligibility does not change
     * during a race, so the ineligible set is fixed. A snapshot takes the offering row lock, so it is a consistent
     * point between two committed operations.
     */
    private static void assertConsistent(OfferingSnapshot s, Set<String> ineligible) {
        SharedAssertions.invariants(s);
        if (s.availableSeats() > 0) {
            assertTrue(ineligible.containsAll(s.waitlistIds()),
                    "seat open while an eligible learner waits: " + s.waitlistIds());
        }
    }

    // ---- Store unavailable ----

    @Test
    void unreachableStoreFailsWithOfferingStoreExceptionWithoutCredentialsAndChangesNothing() {
        HikariDataSource healthy = openPool(url(), 4);
        PostgresLearnerDirectory directory = new PostgresLearnerDirectory(healthy);
        PostgresCourseOfferingService service = new PostgresCourseOfferingService(healthy, CONFIG, directory);
        for (String id : List.of("e1", "e2", "e3", "w1", "n1")) {
            directory.registerLearner(id, Set.of(PREREQ));
        }
        for (String id : List.of("e1", "e2", "e3", "w1")) {
            service.enroll(id);
        }
        OfferingSnapshot before = service.getSnapshot();

        String badPassword = "pw-" + UUID.randomUUID();
        String badUrl = "jdbc:postgresql://127.0.0.1:1/t04_unreachable";
        HikariDataSource unreachable = unreachablePool(badUrl, badPassword);
        SwitchableDataSource routed = new SwitchableDataSource(healthy);
        PostgresCourseOfferingService routedService =
                new PostgresCourseOfferingService(routed, CONFIG, new PostgresLearnerDirectory(routed));
        routed.switchTo(unreachable); // the database goes away under a running service

        List<Executable> operations = List.of(
                () -> routedService.enroll("n1"),
                () -> routedService.drop("e1"),
                () -> routedService.drop("w1"),
                routedService::getSnapshot,
                () -> new PostgresLearnerDirectory(unreachable).registerLearner("n2", Set.of(PREREQ)),
                () -> new PostgresCourseOfferingService(unreachable, CONFIG, new PostgresLearnerDirectory(unreachable)),
                () -> Database.migrate(unreachable));
        for (Executable op : operations) {
            OfferingStoreException e = assertThrows(OfferingStoreException.class, op);
            assertNoCredentials(e, badPassword, badUrl, password(), url());
        }
        // Startup with the production pool factory fails fast as well, also without credentials.
        RuntimeException startup = assertThrows(RuntimeException.class,
                () -> Database.createPool(badUrl, user(), badPassword, 1).close());
        assertNoCredentials(startup, badPassword, badUrl, password(), url());

        assertEquals(before, service.getSnapshot());
        assertTrue(directory.findLearner("n2").isEmpty());
        routed.switchTo(healthy); // the database comes back: the same service object works again
        assertEquals(before, routedService.getSnapshot());
    }

    // ---- Database backstop ----

    @Test
    void databasePrimaryKeyRejectsADuplicateRegistrationInsertedBehindTheService() throws SQLException {
        HikariDataSource ds = openPool(url(), 2);
        PostgresLearnerDirectory directory = new PostgresLearnerDirectory(ds);
        PostgresCourseOfferingService service = new PostgresCourseOfferingService(ds, CONFIG, directory);
        directory.registerLearner("a", Set.of(PREREQ));
        assertEquals(EnrollStatus.ENROLLED, service.enroll("a").status());
        OfferingSnapshot before = service.getSnapshot();

        try (Connection c = ds.getConnection()) {
            for (String insert : List.of(
                    "INSERT INTO registrations (offering_id, learner_id, state) VALUES (?, ?, 'WAITLISTED')",
                    "INSERT INTO registrations (offering_id, learner_id, state, enrolled_seq) "
                            + "VALUES (?, ?, 'ENROLLED', nextval('registration_seq'))")) {
                SQLException e = assertThrows(SQLException.class, () -> {
                    try (PreparedStatement ps = c.prepareStatement(insert)) {
                        ps.setString(1, OFFERING);
                        ps.setString(2, "a");
                        ps.executeUpdate();
                    }
                });
                PSQLException pg = findInChain(e, PSQLException.class);
                assertEquals("23505", pg.getSQLState(), "expected unique_violation");
                assertNotNull(pg.getServerErrorMessage(), "expected a server error report");
                assertEquals("registrations_pkey", pg.getServerErrorMessage().getConstraint(),
                        "expected the primary key to reject it");
            }
        }
        assertEquals(before, service.getSnapshot());
    }

    // ---- helpers ----

    private record Instance(PostgresLearnerDirectory directory, PostgresCourseOfferingService service) {}

    /**
     * Two independent pools and service objects over one database, as two API containers would have. Each pool is
     * warmed to its full size first: HikariCP otherwise returns after one connection and adds the rest slowly on a
     * single thread, so a race started at once would run on one or two connections and be mostly serialized.
     */
    private Instance[] twoInstances(OfferingConfig config) throws SQLException {
        Instance[] instances = new Instance[2];
        for (int i = 0; i < 2; i++) {
            HikariDataSource ds = openPool(url(), BURST_POOL_SIZE);
            warm(ds);
            Database.migrate(ds);
            PostgresLearnerDirectory directory = new PostgresLearnerDirectory(ds);
            instances[i] = new Instance(directory, new PostgresCourseOfferingService(ds, config, directory));
        }
        return instances;
    }

    /** Opens every connection the pool may hold, all at once, then returns them; they stay open as idle. */
    private static void warm(HikariDataSource ds) throws SQLException {
        int size = ds.getMaximumPoolSize();
        List<Connection> held = new ArrayList<>();
        try {
            for (int i = 0; i < size; i++) {
                held.add(ds.getConnection());
            }
        } finally {
            for (Connection c : held) {
                c.close();
            }
        }
        assertEquals(size, ds.getHikariPoolMXBean().getTotalConnections(), "pool not warmed to full size");
    }

    /** Between burst rounds: empties registrations and learners, keeps the offering row the services rely on. */
    private static void resetRegistrationsAndLearners() {
        exec("TRUNCATE registrations, learners");
    }

    /** Runs one task per thread, all released together by a start latch; returns results in task order. */
    private static <T> List<T> race(int threads, IntFunction<Callable<T>> task) throws Exception {
        ExecutorService executor = Executors.newFixedThreadPool(threads);
        try {
            CountDownLatch ready = new CountDownLatch(threads);
            CountDownLatch start = new CountDownLatch(1);
            List<Future<T>> futures = new ArrayList<>();
            for (int i = 0; i < threads; i++) {
                Callable<T> work = task.apply(i);
                futures.add(executor.submit(() -> {
                    ready.countDown();
                    start.await();
                    return work.call();
                }));
            }
            assertTrue(ready.await(10, SECONDS), "workers did not start");
            start.countDown();
            List<T> results = new ArrayList<>();
            for (Future<T> f : futures) {
                results.add(f.get(60, SECONDS));
            }
            return results;
        } finally {
            executor.shutdownNow();
        }
    }

    private HikariDataSource openPool(String url, int size) {
        HikariDataSource ds = Database.createPool(url, user(), password(), size);
        pools.add(ds);
        return ds;
    }

    /** A pool whose server never answers: no fail-fast at creation, so the failure surfaces on the operation. */
    private HikariDataSource unreachablePool(String url, String password) {
        HikariConfig cfg = new HikariConfig();
        cfg.setJdbcUrl(url);
        cfg.setUsername(user());
        cfg.setPassword(password);
        cfg.setMaximumPoolSize(1);
        cfg.setConnectionTimeout(250); // HikariCP minimum
        cfg.setInitializationFailTimeout(-1);
        cfg.setPoolName("t04-unreachable");
        HikariDataSource ds = new HikariDataSource(cfg);
        pools.add(ds);
        return ds;
    }

    private String freshSchema(String name) {
        schemas.add(name);
        exec("DROP SCHEMA IF EXISTS " + name + " CASCADE");
        exec("CREATE SCHEMA " + name);
        return name;
    }

    private static String schemaUrl(String schema) {
        return url() + (url().contains("?") ? "&" : "?") + "currentSchema=" + schema;
    }

    /** Relation name to oid for every table, index and sequence in the schema. */
    private static Map<String, Long> catalog(String schema) throws SQLException {
        Map<String, Long> out = new TreeMap<>();
        try (Connection c = admin.getConnection(); PreparedStatement ps = c.prepareStatement(
                "SELECT c.relname, c.oid FROM pg_class c JOIN pg_namespace n ON n.oid = c.relnamespace "
                        + "WHERE n.nspname = ?")) {
            ps.setString(1, schema);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    out.put(rs.getString(1), rs.getLong(2));
                }
            }
        }
        return out;
    }

    private static long sequenceLastValue(DataSource ds) throws SQLException {
        try (Connection c = ds.getConnection(); Statement st = c.createStatement();
                ResultSet rs = st.executeQuery("SELECT last_value FROM registration_seq")) {
            assertTrue(rs.next());
            return rs.getLong(1);
        }
    }

    /**
     * No message in the whole exception graph may contain a credential or a full JDBC URL. The graph follows
     * causes, suppressed exceptions and {@link SQLException#getNextException()} chains; a visited set stops cycles.
     */
    private static void assertNoCredentials(Throwable thrown, String... forbidden) {
        Set<Throwable> visited = Collections.newSetFromMap(new IdentityHashMap<>());
        Deque<Throwable> pending = new ArrayDeque<>();
        pending.push(thrown);
        while (!pending.isEmpty()) {
            Throwable t = pending.pop();
            if (!visited.add(t)) {
                continue;
            }
            String message = String.valueOf(t.getMessage());
            for (String secret : forbidden) {
                assertFalse(message.contains(secret),
                        t.getClass().getSimpleName() + " message exposes a credential or the JDBC URL");
            }
            if (t.getCause() != null) {
                pending.push(t.getCause());
            }
            for (Throwable suppressed : t.getSuppressed()) {
                pending.push(suppressed);
            }
            if (t instanceof SQLException sql && sql.getNextException() != null) {
                pending.push(sql.getNextException());
            }
        }
    }

    /** The first exception of the given type in the cause chain (HikariCP passes driver exceptions through). */
    private static <T extends Throwable> T findInChain(Throwable thrown, Class<T> type) {
        Set<Throwable> visited = Collections.newSetFromMap(new IdentityHashMap<>());
        for (Throwable t = thrown; t != null && visited.add(t); t = t.getCause()) {
            if (type.isInstance(t)) {
                return type.cast(t);
            }
        }
        throw new AssertionError("no " + type.getSimpleName() + " in the cause chain of " + thrown.getClass());
    }

    private static void exec(String sql) {
        try (Connection c = admin.getConnection(); Statement st = c.createStatement()) {
            st.execute(sql);
        } catch (SQLException e) {
            throw new IllegalStateException(e);
        }
    }

    /** Routes to a pool that can be swapped, so a running service can lose and regain its database. */
    private static final class SwitchableDataSource implements DataSource {
        private final AtomicReference<DataSource> target;

        SwitchableDataSource(DataSource initial) {
            target = new AtomicReference<>(initial);
        }

        void switchTo(DataSource next) {
            target.set(next);
        }

        @Override
        public Connection getConnection() throws SQLException {
            return target.get().getConnection();
        }

        @Override
        public Connection getConnection(String username, String password) throws SQLException {
            return target.get().getConnection(username, password);
        }

        @Override
        public PrintWriter getLogWriter() throws SQLException {
            return target.get().getLogWriter();
        }

        @Override
        public void setLogWriter(PrintWriter out) throws SQLException {
            target.get().setLogWriter(out);
        }

        @Override
        public void setLoginTimeout(int seconds) throws SQLException {
            target.get().setLoginTimeout(seconds);
        }

        @Override
        public int getLoginTimeout() throws SQLException {
            return target.get().getLoginTimeout();
        }

        @Override
        public Logger getParentLogger() throws SQLFeatureNotSupportedException {
            return target.get().getParentLogger();
        }

        @Override
        public <T> T unwrap(Class<T> iface) throws SQLException {
            return target.get().unwrap(iface);
        }

        @Override
        public boolean isWrapperFor(Class<?> iface) throws SQLException {
            return target.get().isWrapperFor(iface);
        }
    }

    /**
     * Gives this class the shared suite's {@code assertInvariants} (test-strategy 4.4: one helper per concern)
     * without running the shared suite: JUnit never discovers a private nested class.
     */
    private static final class SharedAssertions extends CourseOfferingServiceTest {
        private static final SharedAssertions INSTANCE = new SharedAssertions();

        static void invariants(OfferingSnapshot snapshot) {
            INSTANCE.assertInvariants(snapshot);
        }

        @Override
        protected LearnerRegistry createRegistry() {
            throw new UnsupportedOperationException("assertion holder only");
        }

        @Override
        protected CourseOfferingService createService(int capacity) {
            throw new UnsupportedOperationException("assertion holder only");
        }
    }
}
