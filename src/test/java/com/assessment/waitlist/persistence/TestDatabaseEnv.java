package com.assessment.waitlist.persistence;

/**
 * Credentials of the scratch test database, read from the environment (docker-compose.yml sets both for the
 * {@code tests} service). There is no default: a missing variable fails with a message that names it.
 */
final class TestDatabaseEnv {
    private TestDatabaseEnv() {
    }

    static String user() {
        return required("TEST_DATABASE_USER");
    }

    static String password() {
        return required("TEST_DATABASE_PASSWORD");
    }

    private static String required(String name) {
        String value = System.getenv(name);
        if (value == null || value.isEmpty()) {
            throw new IllegalStateException(name + " is not set (docker compose --profile test run sets it)");
        }
        return value;
    }
}
