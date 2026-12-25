package com.assessment.waitlist.http;

import com.assessment.waitlist.model.OfferingConfig;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.Arrays;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * Application configuration parsed from environment variables. A blank variable counts as unset.
 * Error messages name the variable and never contain its value (implementation rule 10).
 */
record AppConfig(
        int port,
        InetAddress bindAddress,
        OfferingConfig offering,
        Optional<String> databaseUrl,
        String dbUser,
        String dbPassword,
        int dbPoolSize,
        int idempotencyMaxEntries,
        Optional<Migrator> migrator
) {
    /** The account for the start-up migration (DDL). Absent: the migration runs as DB_USER. */
    record Migrator(String user, String password) {
        @Override
        public String toString() {
            return "Migrator[redacted]";
        }
    }

    static AppConfig fromEnv(Map<String, String> env) {
        int port = intVar(env, "PORT", "8080");
        if (port < 0 || port > 65535) {
            throw invalid("PORT");
        }
        String bind = env.get("BIND_ADDRESS");
        InetAddress address;
        try {
            address = bind == null || bind.isBlank()
                    ? InetAddress.getLoopbackAddress() : InetAddress.getByName(bind);
        } catch (UnknownHostException e) {
            throw invalid("BIND_ADDRESS");
        }
        Set<String> prerequisites = Arrays.stream(get(env, "PREREQUISITES", "").split(","))
                .map(String::strip).filter(s -> !s.isEmpty()).collect(Collectors.toSet());
        String offeringId = get(env, "OFFERING_ID", "CS201");
        if (!offeringId.equals(offeringId.strip())) {
            throw invalid("OFFERING_ID");
        }
        int capacity = intVar(env, "CAPACITY", "30");
        if (capacity < 1) {
            throw invalid("CAPACITY");
        }
        OfferingConfig offering = new OfferingConfig(offeringId, capacity, prerequisites);

        String url = env.get("DATABASE_URL");
        Optional<String> databaseUrl = url == null || url.isBlank() ? Optional.empty() : Optional.of(url);
        int poolSize = intVar(env, "DB_POOL_SIZE", "10");
        if (poolSize < 1) {
            throw invalid("DB_POOL_SIZE");
        }
        // in-memory store only; the same default as InMemoryCourseOfferingService (http may not depend on service)
        int maxStored = intVar(env, "IDEMPOTENCY_MAX_ENTRIES", "10000");
        if (maxStored < 1) {
            throw invalid("IDEMPOTENCY_MAX_ENTRIES");
        }
        return new AppConfig(port, address, offering, databaseUrl,
                get(env, "DB_USER", "waitlist"), get(env, "DB_PASSWORD", ""), poolSize, maxStored,
                migrator(env));
    }

    /** Both variables or neither: half a setting must not silently fall back to DB_USER. */
    private static Optional<Migrator> migrator(Map<String, String> env) {
        String user = get(env, "DB_MIGRATOR_USER", "");
        String password = get(env, "DB_MIGRATOR_PASSWORD", "");
        if (user.isEmpty() && password.isEmpty()) {
            return Optional.empty();
        }
        if (user.isEmpty() || password.isEmpty()) {
            String missing = user.isEmpty() ? "DB_MIGRATOR_USER" : "DB_MIGRATOR_PASSWORD";
            throw new IllegalArgumentException("Invalid configuration: " + missing
                    + " is not set (set DB_MIGRATOR_USER and DB_MIGRATOR_PASSWORD together, or neither).");
        }
        return Optional.of(new Migrator(user, password));
    }

    /** The password and URL are never printed. */
    @Override
    public String toString() {
        return "AppConfig[port=" + port + ", offering=" + offering.offeringId()
                + ", store=" + (databaseUrl.isPresent() ? "postgresql" : "in-memory") + "]";
    }

    private static String get(Map<String, String> env, String name, String fallback) {
        String v = env.get(name);
        return v == null || v.isBlank() ? fallback : v;
    }

    private static int intVar(Map<String, String> env, String name, String fallback) {
        try {
            return Integer.parseInt(get(env, name, fallback));
        } catch (NumberFormatException e) {
            throw invalid(name);
        }
    }

    private static IllegalArgumentException invalid(String name) {
        return new IllegalArgumentException("Invalid configuration: " + name + " has an invalid value.");
    }
}
