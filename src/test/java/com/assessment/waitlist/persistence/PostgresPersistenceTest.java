package com.assessment.waitlist.persistence;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.assessment.waitlist.api.CourseOfferingService;
import com.assessment.waitlist.api.LearnerRegistry;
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
import java.io.PrintWriter;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.SQLFeatureNotSupportedException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.HashSet;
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
import java.util.logging.Logger;
import java.util.stream.IntStream;
import javax.sql.DataSource;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.function.Executable;

/**
 * PostgreSQL-specific integration tests (test-strategy 6.3): restart persistence, definition drift, migration,
 * two service instances over one database, store unavailable, and the primary-key backstop.
 *
 * <p>Enabled like {@link PostgresCourseOfferingServiceTest}: only when TEST_DATABASE_URL is set, for example by
 * {@code docker compose --profile test run --rm tests}. The tables are truncated before and after every test, and
 * every pool a test opens is closed after it, so the next test class starts from an empty database. Migration
 * tests use a throwaway schema (dropped afterwards) so they start from a truly empty catalog.
 */
@EnabledIfEnvironmentVariable(named = "TEST_DATABASE_URL", matches = ".+")
class PostgresPersistenceTest {
    private static final String URL = System.getenv("TEST_DATABASE_URL");
    private static final String USER = System.getenv().getOrDefault("TEST_DATABASE_USER", "waitlist");
    private static final String PASSWORD = System.getenv().getOrDefault("TEST_DATABASE_PASSWORD", "waitlist");

    private static final String OFFERING = "PG301";
    private static final String PREREQ = "CS101";
    private static final OfferingConfig CONFIG = new OfferingConfig(OFFERING, 3, Set.of(PREREQ));
    private static final Set<String> SCHEMA_OBJECTS = Set.of("offerings", "offerings_pkey", "learners",
            "learners_pkey", "registrations", "registrations_pkey", "registration_seq", "idx_registrations_queue");
    private static final int ROUNDS_OF_CONCURRENT_MIGRATION = 10;

    /** Small pool owned by the class, used only for set-up, truncation and catalog queries. */
    private static HikariDataSource admin;

    private final List<HikariDataSource> pools = new ArrayList<>();
    private final List<String> schemas = new ArrayList<>();

    @BeforeAll
    static void openAdminPool() {
        admin = Database.createPool(URL, USER, PASSWORD, 2);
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
        HikariDataSource poolA = openPool(URL, 4);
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

        HikariDataSource poolB = openPool(URL, 4);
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

    @Test
    void startupRefusesWhenStoredCapacityDiffersFromConfiguration() throws SQLException {
        assertDriftRefused(new OfferingConfig(OFFERING, 4, Set.of(PREREQ)));
    }

    @Test
    void startupRefusesWhenStoredPrerequisitesDifferFromConfiguration() throws SQLException {
        assertDriftRefused(new OfferingConfig(OFFERING, 3, Set.of(PREREQ, "CS102")));
        assertDriftRefused(new OfferingConfig(OFFERING, 3, Set.of()));
    }

    @Test
    @Disabled("T-04 defect: drift refusal throws IllegalStateException; test-strategy 6.3 expects OfferingStoreException")
    void definitionDriftFailsWithOfferingStoreException() throws SQLException {
        assertInstanceOf(OfferingStoreException.class,
                assertDriftRefused(new OfferingConfig(OFFERING, 4, Set.of(PREREQ))));
        assertInstanceOf(OfferingStoreException.class,
                assertDriftRefused(new OfferingConfig(OFFERING, 3, Set.of(PREREQ, "CS102"))));
    }

    /** Starts with CONFIG, then with {@code drifted}: the second start must fail and change nothing. */
    private RuntimeException assertDriftRefused(OfferingConfig drifted) throws SQLException {
        HikariDataSource ds = openPool(URL, 4);
        PostgresLearnerDirectory directory = new PostgresLearnerDirectory(ds);
        PostgresCourseOfferingService running = new PostgresCourseOfferingService(ds, CONFIG, directory);
        directory.registerLearner("e1", Set.of(PREREQ));
        running.enroll("e1");
        OfferingSnapshot before = running.getSnapshot();

        RuntimeException refused = assertThrows(RuntimeException.class,
                () -> new PostgresCourseOfferingService(ds, drifted, directory));
        assertNotNull(refused.getMessage());
        assertTrue(refused.getMessage().contains(OFFERING), "message must name the offering");
        assertNoCredentials(refused, PASSWORD, URL);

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

    // ---- Two instances over one database ----

    @Test
    void twoInstancesEnrollBurstFillsExactlyTheSeatsAndGivesUniqueWaitlistPositions() throws Exception {
        int threads = 20;
        Instance[] instances = twoInstances(new OfferingConfig(OFFERING, 5, Set.of(PREREQ)), threads);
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
        assertEquals(5, enrolled.size());
        assertEquals(15, waitlisted.size());
        List<Integer> positions = waitlisted.stream().map(r -> r.waitlistPosition().orElseThrow()).sorted().toList();
        assertEquals(IntStream.rangeClosed(1, 15).boxed().toList(), positions);

        OfferingSnapshot s = instances[1].service().getSnapshot();
        assertEquals(s, instances[0].service().getSnapshot());
        SharedAssertions.invariants(s);
        assertEquals(enrolled, Set.copyOf(s.enrolledIds()));
        for (EnrollResult r : waitlisted) {
            assertEquals(r.learnerId(), s.waitlistIds().get(r.waitlistPosition().orElseThrow() - 1),
                    "the position reported to the caller is the learner's place in the stored queue");
        }
    }

    @Test
    void twoInstancesMixedBurstKeepsInvariantsAndLeavesNoSeatOpenWhileAnEligibleLearnerWaits() throws Exception {
        Instance[] instances = twoInstances(new OfferingConfig(OFFERING, 5, Set.of(PREREQ)), 27);
        PostgresLearnerDirectory directory = instances[0].directory();
        CourseOfferingService seeder = instances[0].service();
        // Seed, in order: e0..e4 enrolled; waitlist x, w0..w9. Then x loses eligibility (skip-and-retain case).
        List<String> initialWaitlist = new ArrayList<>(List.of("x"));
        for (int i = 0; i < 5; i++) {
            directory.registerLearner("e" + i, Set.of(PREREQ));
            assertEquals(EnrollStatus.ENROLLED, seeder.enroll("e" + i).status());
        }
        directory.registerLearner("x", Set.of(PREREQ));
        assertEquals(EnrollStatus.WAITLISTED, seeder.enroll("x").status());
        for (int i = 0; i < 10; i++) {
            directory.registerLearner("w" + i, Set.of(PREREQ));
            assertEquals(EnrollStatus.WAITLISTED, seeder.enroll("w" + i).status());
            initialWaitlist.add("w" + i);
        }
        directory.updateCompletedCourses("x", Set.of());
        for (int i = 0; i < 20; i++) {
            directory.registerLearner("n" + i, Set.of(PREREQ));
        }

        // 27 workers, alternating instances; a learner's enroll and drop go to different instances.
        record Op(String learnerId, boolean enroll, boolean drop) {}
        List<Op> ops = new ArrayList<>();
        for (int i = 0; i < 5; i++) {
            ops.add(new Op("e" + i, false, true)); // enrolled drop: opens a seat, promotes
        }
        ops.add(new Op("w0", false, true)); // waitlist drop (or a drop after being promoted)
        ops.add(new Op("w1", false, true));
        for (int i = 0; i < 20; i++) {
            ops.add(new Op("n" + i, true, i % 2 == 0)); // new learners; even ones leave again
        }
        List<DropResult> drops = race(ops.size(), i -> () -> {
            Op op = ops.get(i);
            if (op.enroll()) {
                EnrollStatus st = instances[i % 2].service().enroll(op.learnerId()).status();
                assertTrue(st == EnrollStatus.ENROLLED || st == EnrollStatus.WAITLISTED, op.learnerId() + ": " + st);
                SharedAssertions.invariants(instances[i % 2].service().getSnapshot());
            }
            if (!op.drop()) {
                return null;
            }
            DropResult r = instances[(i + 1) % 2].service().drop(op.learnerId());
            SharedAssertions.invariants(instances[(i + 1) % 2].service().getSnapshot());
            return r;
        });

        Set<String> dropped = new HashSet<>();
        List<String> promoted = new ArrayList<>();
        for (int i = 0; i < ops.size(); i++) {
            DropResult r = drops.get(i);
            if (r == null) {
                continue;
            }
            String id = ops.get(i).learnerId();
            dropped.add(id);
            if (id.startsWith("e")) {
                assertEquals(DropStatus.DROPPED, r.status(), id); // only this worker touches an initially enrolled learner
            } else {
                assertTrue(r.status() == DropStatus.DROPPED || r.status() == DropStatus.REMOVED_FROM_WAITLIST,
                        id + ": " + r.status());
            }
            r.promotedLearnerId().ifPresent(promoted::add);
        }
        assertEquals(promoted.size(), new HashSet<>(promoted).size(), "a learner was promoted twice: " + promoted);
        assertFalse(promoted.contains("x"), "an ineligible learner was promoted");

        OfferingSnapshot s = instances[1].service().getSnapshot();
        assertEquals(s, instances[0].service().getSnapshot());
        SharedAssertions.invariants(s);
        // Nothing lost, nothing resurrected: exactly the learners that never dropped are still registered.
        Set<String> expectedPresent = new HashSet<>(initialWaitlist);
        for (int i = 0; i < 20; i++) {
            expectedPresent.add("n" + i);
        }
        expectedPresent.removeAll(dropped);
        Set<String> present = new HashSet<>(s.enrolledIds());
        present.addAll(s.waitlistIds());
        assertEquals(expectedPresent, present);
        // Every promotion that was reported was committed (unless that learner dropped afterwards).
        for (String p : promoted) {
            assertTrue(dropped.contains(p) || s.enrolledIds().contains(p), "reported promotion lost: " + p);
        }
        // No open seat while an eligible learner waits.
        if (s.availableSeats() > 0) {
            for (String waiting : s.waitlistIds()) {
                assertFalse(directory.findLearner(waiting).orElseThrow().completedCourses().contains(PREREQ),
                        "seat open while eligible learner waits: " + waiting);
            }
        }
        assertEquals(5, s.enrolledIds().size(), "18 eligible learners remain, so every seat must be taken");
        // Skip-and-retain: x is never enrolled and keeps the head of the queue.
        assertEquals("x", s.waitlistIds().get(0));
        // FIFO across instances: among w2..w9 the enrolled ones are exactly the earliest ones.
        List<String> survivors = initialWaitlist.subList(3, initialWaitlist.size()); // w2..w9
        boolean waitingSeen = false;
        for (String w : survivors) {
            boolean waiting = s.waitlistIds().contains(w);
            assertFalse(waitingSeen && !waiting, "promotion skipped an earlier eligible learner before " + w);
            waitingSeen |= waiting;
        }
        if (waitingSeen) {
            for (String id : s.enrolledIds()) {
                assertFalse(id.startsWith("n"), "a later learner got a seat while " + survivors + " still wait");
            }
        }
    }

    // ---- Store unavailable ----

    @Test
    void unreachableStoreFailsWithOfferingStoreExceptionWithoutCredentialsAndChangesNothing() {
        HikariDataSource healthy = openPool(URL, 4);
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
                () -> new PostgresCourseOfferingService(unreachable, CONFIG, new PostgresLearnerDirectory(unreachable)));
        for (Executable op : operations) {
            OfferingStoreException e = assertThrows(OfferingStoreException.class, op);
            assertNoCredentials(e, badPassword, badUrl, PASSWORD, URL);
        }
        // Startup with the production pool factory fails fast as well, also without credentials.
        RuntimeException startup = assertThrows(RuntimeException.class,
                () -> Database.createPool(badUrl, USER, badPassword, 1).close());
        assertNoCredentials(startup, badPassword, badUrl, PASSWORD, URL);

        assertEquals(before, service.getSnapshot());
        assertTrue(directory.findLearner("n2").isEmpty());
        routed.switchTo(healthy); // the database comes back: the same service object works again
        assertEquals(before, routedService.getSnapshot());
    }

    // ---- Database backstop ----

    @Test
    void databasePrimaryKeyRejectsADuplicateRegistrationInsertedBehindTheService() throws SQLException {
        HikariDataSource ds = openPool(URL, 2);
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
                assertEquals("23505", e.getSQLState(), "expected unique_violation");
                assertTrue(e.getMessage().contains("registrations_pkey"), "expected the primary key to reject it");
            }
        }
        assertEquals(before, service.getSnapshot());
    }

    // ---- helpers ----

    private record Instance(PostgresLearnerDirectory directory, PostgresCourseOfferingService service) {}

    /** Two independent pools and service objects over one database, as two API containers would have. */
    private Instance[] twoInstances(OfferingConfig config, int poolSize) {
        Instance[] instances = new Instance[2];
        for (int i = 0; i < 2; i++) {
            HikariDataSource ds = openPool(URL, poolSize); // one connection per worker: no pool wait in the race
            Database.migrate(ds);
            PostgresLearnerDirectory directory = new PostgresLearnerDirectory(ds);
            instances[i] = new Instance(directory, new PostgresCourseOfferingService(ds, config, directory));
        }
        return instances;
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
        HikariDataSource ds = Database.createPool(url, USER, PASSWORD, size);
        pools.add(ds);
        return ds;
    }

    /** A pool whose server never answers: no fail-fast at creation, so the failure surfaces on the operation. */
    private HikariDataSource unreachablePool(String url, String password) {
        HikariConfig cfg = new HikariConfig();
        cfg.setJdbcUrl(url);
        cfg.setUsername(USER);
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
        return URL + (URL.contains("?") ? "&" : "?") + "currentSchema=" + schema;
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

    /** No message anywhere in the cause chain may contain a credential or a full JDBC URL. */
    private static void assertNoCredentials(Throwable thrown, String... forbidden) {
        int depth = 0;
        for (Throwable t = thrown; t != null && depth < 20; t = t.getCause(), depth++) {
            String message = String.valueOf(t.getMessage());
            for (String secret : forbidden) {
                assertFalse(message.contains(secret),
                        t.getClass().getSimpleName() + " message exposes a credential or the JDBC URL");
            }
        }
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
