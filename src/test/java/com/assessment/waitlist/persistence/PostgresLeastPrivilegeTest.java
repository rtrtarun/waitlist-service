package com.assessment.waitlist.persistence;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.assessment.waitlist.model.EnrollStatus;
import com.assessment.waitlist.model.OfferingConfig;
import com.zaxxer.hikari.HikariDataSource;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.stream.IntStream;
import org.flywaydb.core.api.FlywayException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

/**
 * H2-08: runs the real docker/postgres/roles.sql, then the service with a migrator and a DML-only app role. Each
 * test has a database and two roles of its own (roles are cluster-wide, so their names are unique); the test
 * account is the superuser that the Compose, CI and Testcontainers databases provide.
 */
@ExtendWith(TestDatabaseEnv.Condition.class)
class PostgresLeastPrivilegeTest {
    private static final Path ROLES_SQL = Path.of("docker", "postgres", "roles.sql");
    private static final OfferingConfig CONFIG = new OfferingConfig("LP101", 1, Set.of());
    private static final String DENIED = "42501"; // insufficient_privilege

    private final String suffix = UUID.randomUUID().toString().substring(0, 8);
    private final String database = "lp_" + suffix;
    private final String app = "lp_app_" + suffix;
    private final String migrator = "lp_migrator_" + suffix;
    private final String appPassword = "a-" + UUID.randomUUID();
    private final String migratorPassword = "m-" + UUID.randomUUID();
    private final List<HikariDataSource> pools = new ArrayList<>();

    @BeforeEach
    void createDatabase() throws SQLException {
        execute(admin(TestDatabaseEnv.url()), "CREATE DATABASE " + database);
    }

    @AfterEach
    void dropDatabaseAndRoles() throws SQLException {
        pools.forEach(HikariDataSource::close);
        execute(admin(TestDatabaseEnv.url()), "DROP DATABASE IF EXISTS " + database + " WITH (FORCE)",
                "DROP ROLE IF EXISTS " + app, "DROP ROLE IF EXISTS " + migrator);
    }

    @Test
    void appRoleServesEveryOperationAndHasDmlOnEveryTableAndSequence() throws Exception {
        createRoles();
        HikariDataSource pool = appPool();
        Database.migrate(pool, migrator, migratorPassword);

        var directory = new PostgresLearnerDirectory(pool);
        var service = new PostgresCourseOfferingService(pool, CONFIG, directory);
        directory.registerLearner("a", Set.of());
        directory.registerLearner("b", Set.of());
        assertEquals(EnrollStatus.ENROLLED, service.enroll("a").status());
        assertEquals(EnrollStatus.WAITLISTED, service.enroll("b").status());
        assertEquals("b", service.drop("a").promotedLearnerId().orElseThrow());

        // What a later migration (run by the migrator) creates needs no further grant.
        execute(connect(migrator, migratorPassword), "CREATE TABLE later_feature (id bigserial PRIMARY KEY, v text)",
                "CREATE SEQUENCE later_sequence");

        try (Connection c = pool.getConnection(); Statement st = c.createStatement()) {
            List<String> tables = column(c, "SELECT tablename FROM pg_tables WHERE schemaname = 'public' "
                    + "AND tablename <> 'flyway_schema_history'");
            assertEquals(Set.of("offerings", "learners", "registrations", "idempotency_keys", "later_feature"),
                    Set.copyOf(tables));
            c.setAutoCommit(false);
            // Fixed statements: the assertion above pins the set of tables. Referencing rows are deleted first.
            for (String dml : List.of(
                    "SELECT * FROM registrations", "SELECT * FROM offerings", "SELECT * FROM learners",
                    "SELECT * FROM later_feature", "SELECT * FROM idempotency_keys",
                    "UPDATE registrations SET state = state", "UPDATE offerings SET capacity = capacity",
                    "UPDATE learners SET completed_courses = completed_courses", "UPDATE later_feature SET v = v",
                    "UPDATE idempotency_keys SET status = status",
                    "DELETE FROM registrations", "DELETE FROM offerings", "DELETE FROM learners",
                    "DELETE FROM later_feature", "DELETE FROM idempotency_keys")) {
                st.execute(dml);
            }
            st.executeUpdate("INSERT INTO offerings (offering_id, capacity, prerequisites) VALUES ('X', 1, '{}')");
            st.executeUpdate("INSERT INTO idempotency_keys (offering_id, scope_hash, request_hash, status, body) "
                    + "VALUES ('X', 's', 'r', 200, '{}')");
            st.executeUpdate("INSERT INTO later_feature (v) VALUES ('x')"); // uses the table's own sequence
            List<String> sequences = column(c,
                    "SELECT sequencename FROM pg_sequences WHERE schemaname = 'public'");
            assertEquals(Set.of("registration_seq", "later_feature_id_seq", "later_sequence"), Set.copyOf(sequences));
            try (PreparedStatement use = c.prepareStatement(
                    "SELECT nextval(?::regclass), has_sequence_privilege(?, 'SELECT')")) {
                for (String sequence : sequences) {
                    use.setString(1, sequence);
                    use.setString(2, sequence);
                    try (ResultSet rs = use.executeQuery()) {
                        rs.next();
                        assertTrue(rs.getBoolean(2), sequence);
                    }
                }
            }
            c.rollback();
        }
    }

    @Test
    void appRoleCannotRunDdlOrRewriteTheMigrationHistory() throws Exception {
        createRoles();
        HikariDataSource pool = appPool();
        Database.migrate(pool, migrator, migratorPassword);

        for (String forbidden : List.of(
                "CREATE TABLE intruder (id int)",
                "CREATE TEMPORARY TABLE intruder (id int)",
                "CREATE SCHEMA intruder",
                "CREATE SEQUENCE intruder",
                "CREATE FUNCTION intruder() RETURNS int LANGUAGE sql AS 'SELECT 1'",
                "CREATE INDEX intruder ON registrations (state)",
                "ALTER TABLE registrations ADD COLUMN intruder int",
                "ALTER TABLE registrations DISABLE TRIGGER ALL",
                "ALTER SEQUENCE registration_seq RESTART",
                "DROP TABLE registrations",
                "DROP SEQUENCE registration_seq",
                "TRUNCATE registrations",
                "SELECT setval('registration_seq', 1)",
                "SET ROLE " + migrator,
                "CREATE ROLE intruder_" + suffix,
                "CREATE DATABASE intruder_" + suffix,
                "DELETE FROM flyway_schema_history",
                "UPDATE flyway_schema_history SET success = false",
                "INSERT INTO flyway_schema_history (installed_rank, description, type, script, installed_by, "
                        + "execution_time, success) VALUES (99, 'x', 'SQL', 'x', 'x', 0, true)")) {
            try (Connection c = pool.getConnection(); Statement st = c.createStatement()) {
                SQLException e = assertThrows(SQLException.class, () -> st.execute(forbidden), forbidden);
                assertEquals(DENIED, e.getSQLState(), forbidden);
            }
        }
    }

    @Test
    void failedMigrationStillLeavesTheHistoryReadOnlyForTheAppRole() throws Exception {
        // V3 creates this table without IF NOT EXISTS, so Flyway fails after it has created its history table.
        execute(admin(url()), "CREATE TABLE idempotency_keys (id int)");
        createRoles();
        HikariDataSource pool = appPool();

        OfferingStoreException failure = assertThrows(OfferingStoreException.class,
                () -> Database.migrate(pool, migrator, migratorPassword));

        assertInstanceOf(FlywayException.class, failure.getCause());
        assertEquals(0, failure.getCause().getSuppressed().length);
        try (Connection c = pool.getConnection(); Statement st = c.createStatement()) {
            SQLException e = assertThrows(SQLException.class,
                    () -> st.execute("DELETE FROM flyway_schema_history"));
            assertEquals(DENIED, e.getSQLState());
        }
    }

    @Test
    void initScriptTurnsStatementLoggingOffBeforeItSendsThePasswords() throws Exception {
        String script = Files.readString(ROLES_SQL.resolveSibling("init-roles.sh"), StandardCharsets.UTF_8);
        int passwords = script.indexOf("set_config('roles.app_password'");
        assertTrue(passwords >= 0, "password statement not found");
        for (String setting : List.of("log_statement = 'none'", "log_min_error_statement = 'panic'",
                "log_min_duration_statement = -1", "log_min_duration_sample = -1",
                "log_transaction_sample_rate = 0", "log_duration = off")) {
            int at = script.indexOf("\nSET " + setting + ";");
            assertTrue(at >= 0 && at < passwords, setting);
        }
    }

    @Test
    void rerunningTheScriptRemovesRiskyMembershipsOfTheAppRole() throws Exception {
        createRoles();
        execute(admin(url()), "GRANT " + migrator + " TO " + app, "GRANT pg_write_all_data TO " + app,
                "GRANT pg_read_all_data TO " + app);

        createRoles();

        try (Connection c = admin(url()); PreparedStatement ps = c.prepareStatement(
                "SELECT count(*) FROM pg_auth_members WHERE member = ?::regrole")) {
            ps.setString(1, app);
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                assertEquals(0, rs.getInt(1));
            }
        }
    }

    @Test
    void scriptRefusesEqualPasswordsWithoutPrintingThem() {
        SQLException e = assertThrows(SQLException.class, () -> createRoles(appPassword, appPassword));
        assertTrue(e.getMessage().contains("passwords must differ"), "unexpected refusal");
        assertFalse(e.getMessage().contains(appPassword), "message leaks the password");
    }

    @Test
    void volumeFromBeforeTheRolesIsHandedOverAndTheScriptCanRunAgain() throws Exception {
        HikariDataSource superuser = pool(TestDatabaseEnv.user(), TestDatabaseEnv.password());
        Database.migrate(superuser); // the single-account deployment that existed before H2-08
        var directory = new PostgresLearnerDirectory(superuser);
        new PostgresCourseOfferingService(superuser, CONFIG, directory);
        directory.registerLearner("old", Set.of());

        createRoles();
        createRoles();

        HikariDataSource pool = appPool();
        Database.migrate(pool, migrator, migratorPassword);
        var service = new PostgresCourseOfferingService(pool, CONFIG, new PostgresLearnerDirectory(pool));
        assertEquals(EnrollStatus.ENROLLED, service.enroll("old").status());
        assertDoesNotThrow(() -> execute(connect(migrator, migratorPassword),
                "ALTER TABLE registrations ADD COLUMN later int", "ALTER SEQUENCE registration_seq CACHE 1"));
    }

    @Test
    void severalInstancesStartingAtOnceWithBothRolesAllSucceed() throws Exception {
        createRoles();
        List<HikariDataSource> instances = IntStream.range(0, 4).mapToObj(i -> appPool()).toList();

        List<CompletableFuture<Void>> starts = instances.stream()
                .map(pool -> CompletableFuture.runAsync(
                        () -> Database.migrate(pool, migrator, migratorPassword)))
                .toList();
        starts.forEach(CompletableFuture::join);

        try (Connection c = instances.get(0).getConnection()) {
            assertEquals(List.of("1", "2"), column(c,
                    "SELECT version FROM flyway_schema_history ORDER BY installed_rank").subList(0, 2));
        }
    }

    // ---- helpers ----

    /** As init-roles.sh does: the settings in the session, then the script. */
    private void createRoles() throws Exception {
        createRoles(appPassword, migratorPassword);
    }

    private void createRoles(String forApp, String forMigrator) throws Exception {
        try (Connection c = admin(url());
                PreparedStatement set = c.prepareStatement("SELECT set_config(?, ?, false)");
                Statement st = c.createStatement()) {
            for (String[] setting : new String[][] {{"app_user", app}, {"app_password", forApp},
                    {"migrator_user", migrator}, {"migrator_password", forMigrator}}) {
                set.setString(1, "roles." + setting[0]);
                set.setString(2, setting[1]);
                set.executeQuery().close();
            }
            st.execute(Files.readString(ROLES_SQL, StandardCharsets.UTF_8));
        }
    }

    private String url() {
        return TestDatabaseEnv.url().replaceFirst("(//[^/]+/)[^?]*", "$1" + database);
    }

    private HikariDataSource appPool() {
        return pool(app, appPassword);
    }

    private HikariDataSource pool(String user, String password) {
        HikariDataSource ds = Database.createPool(url(), user, password, 2);
        pools.add(ds);
        return ds;
    }

    private Connection connect(String user, String password) throws SQLException {
        return DriverManager.getConnection(url(), user, password);
    }

    private static Connection admin(String jdbcUrl) throws SQLException {
        return DriverManager.getConnection(jdbcUrl, TestDatabaseEnv.user(), TestDatabaseEnv.password());
    }

    /** Runs the statements and closes the connection. */
    private static void execute(Connection connection, String... statements) throws SQLException {
        try (Connection c = connection; Statement st = c.createStatement()) {
            for (String sql : statements) {
                st.execute(sql);
            }
        }
    }

    private static List<String> column(Connection c, String query) throws SQLException {
        try (Statement st = c.createStatement(); ResultSet rs = st.executeQuery(query)) {
            List<String> values = new ArrayList<>();
            while (rs.next()) {
                values.add(rs.getString(1));
            }
            return values;
        }
    }
}
