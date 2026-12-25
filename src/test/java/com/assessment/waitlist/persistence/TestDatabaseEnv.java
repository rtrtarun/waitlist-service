package com.assessment.waitlist.persistence;

import java.security.SecureRandom;
import java.util.Base64;
import java.util.Optional;
import org.junit.jupiter.api.extension.ConditionEvaluationResult;
import org.junit.jupiter.api.extension.ExecutionCondition;
import org.junit.jupiter.api.extension.ExtensionContext;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * Where the PostgreSQL tests get their scratch database (they TRUNCATE the tables).
 *
 * <ol>
 *   <li>When {@code TEST_DATABASE_URL} is set (the Compose {@code tests} service), that database is used, with
 *       {@code TEST_DATABASE_USER} and {@code TEST_DATABASE_PASSWORD}. There is no default: a missing variable fails
 *       with a message that names it.</li>
 *   <li>Otherwise a PostgreSQL container is started through Testcontainers, one per JVM and shared by every
 *       PostgreSQL test class, with a throwaway random password. Testcontainers' Ryuk sidecar removes it when the
 *       JVM exits.</li>
 *   <li>With neither (no URL, no reachable Docker daemon) the PostgreSQL classes are reported as skipped with the
 *       reason, never as passed. A container that cannot be started although Docker is reachable is an error.</li>
 * </ol>
 */
final class TestDatabaseEnv {
    /** Exact image tag (rule 9). The Compose {@code testdb} uses the same major version. */
    static final String POSTGRES_IMAGE = "postgres:16.16-alpine";

    private static final SecureRandom RANDOM = new SecureRandom();
    private static final String SKIP_REASON =
            "TEST_DATABASE_URL is not set and Testcontainers cannot use Docker (not running, or not reachable); "
                    + "set TEST_DATABASE_URL or start Docker to run the PostgreSQL tests";

    private static Resolved resolved;

    private TestDatabaseEnv() {
    }

    /** Empty when a database is available; otherwise why the PostgreSQL tests cannot run. */
    static synchronized Optional<String> skipReason() {
        return resolve().skipReason == null ? Optional.empty() : Optional.of(resolve().skipReason);
    }

    static String url() {
        return available().url;
    }

    static String user() {
        return available().user;
    }

    static String password() {
        return available().password;
    }

    private static synchronized Resolved available() {
        Resolved r = resolve();
        if (r.skipReason != null) {
            throw new IllegalStateException(r.skipReason);
        }
        return r;
    }

    private static Resolved resolve() {
        if (resolved == null) {
            resolved = fromEnvironment().orElseGet(TestDatabaseEnv::fromContainer);
        }
        return resolved;
    }

    private static Optional<Resolved> fromEnvironment() {
        String url = System.getenv("TEST_DATABASE_URL");
        if (url == null || url.isEmpty()) {
            return Optional.empty();
        }
        return Optional.of(new Resolved(url, required("TEST_DATABASE_USER"), required("TEST_DATABASE_PASSWORD"), null));
    }

    private static Resolved fromContainer() {
        if (!DockerClientFactory.instance().isDockerAvailable()) {
            return new Resolved(null, null, null, SKIP_REASON);
        }
        byte[] random = new byte[24];
        RANDOM.nextBytes(random);
        String password = Base64.getUrlEncoder().withoutPadding().encodeToString(random);
        PostgreSQLContainer container = new PostgreSQLContainer(POSTGRES_IMAGE)
                .withDatabaseName("waitlist")
                .withUsername("waitlist")
                .withPassword(password);
        container.start();
        return new Resolved(container.getJdbcUrl(), "waitlist", password, null);
    }

    private static String required(String name) {
        String value = System.getenv(name);
        if (value == null || value.isEmpty()) {
            throw new IllegalStateException(name + " is not set (docker compose --profile test run sets it)");
        }
        return value;
    }

    private record Resolved(String url, String user, String password, String skipReason) {
    }

    /** JUnit condition for the PostgreSQL test classes: disabled, with the reason, when no database is available. */
    static final class Condition implements ExecutionCondition {
        @Override
        public ConditionEvaluationResult evaluateExecutionCondition(ExtensionContext context) {
            return skipReason().map(ConditionEvaluationResult::disabled)
                    .orElseGet(() -> ConditionEvaluationResult.enabled("PostgreSQL test database available"));
        }
    }
}
