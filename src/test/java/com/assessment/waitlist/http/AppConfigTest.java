package com.assessment.waitlist.http;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.InetAddress;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class AppConfigTest {
    private static final String BAD = "zz-secret-value-9";

    @Test
    void defaults() {
        AppConfig c = AppConfig.fromEnv(Map.of());
        assertEquals(8080, c.port());
        assertEquals(InetAddress.getLoopbackAddress(), c.bindAddress());
        assertEquals("CS201", c.offering().offeringId());
        assertEquals(30, c.offering().capacity());
        assertTrue(c.offering().prerequisites().isEmpty());
        assertTrue(c.databaseUrl().isEmpty());
        assertEquals("waitlist", c.dbUser());
        assertEquals("", c.dbPassword());
        assertEquals(10, c.dbPoolSize());
        assertEquals(10_000, c.idempotencyMaxEntries());
    }

    @Test
    void blankVariablesCountAsUnset() {
        AppConfig c = AppConfig.fromEnv(Map.of("PORT", " ", "CAPACITY", "", "OFFERING_ID", "  ",
                "DATABASE_URL", " ", "BIND_ADDRESS", " ", "DB_POOL_SIZE", ""));
        assertEquals(8080, c.port());
        assertEquals(30, c.offering().capacity());
        assertEquals("CS201", c.offering().offeringId());
        assertTrue(c.databaseUrl().isEmpty());
        assertEquals(10, c.dbPoolSize());
    }

    @Test
    void validValuesAreParsed() {
        AppConfig c = AppConfig.fromEnv(Map.of("PORT", "9000", "BIND_ADDRESS", "127.0.0.1",
                "OFFERING_ID", "X1", "CAPACITY", "5", "DATABASE_URL", "jdbc:postgresql://h:5432/d",
                "DB_USER", "u", "DB_PASSWORD", "p", "DB_POOL_SIZE", "3", "IDEMPOTENCY_MAX_ENTRIES", "7"));
        assertEquals(9000, c.port());
        assertEquals("127.0.0.1", c.bindAddress().getHostAddress());
        assertEquals("X1", c.offering().offeringId());
        assertEquals(5, c.offering().capacity());
        assertEquals("jdbc:postgresql://h:5432/d", c.databaseUrl().orElseThrow());
        assertEquals("u", c.dbUser());
        assertEquals("p", c.dbPassword());
        assertEquals(3, c.dbPoolSize());
        assertEquals(7, c.idempotencyMaxEntries());
    }

    @Test
    void prerequisitesAreStrippedDeduplicatedAndEmptyItemsDropped() {
        AppConfig c = AppConfig.fromEnv(Map.of("PREREQUISITES", " CS101 , ,CS102,,CS101 ,"));
        assertEquals(Set.of("CS101", "CS102"), c.offering().prerequisites());
    }

    @Test
    void onlyCommasAndSpacesMeansNoPrerequisites() {
        assertTrue(AppConfig.fromEnv(Map.of("PREREQUISITES", " , ,")).offering().prerequisites().isEmpty());
    }

    @ParameterizedTest
    @CsvSource({
            "PORT, notanumber",
            "PORT, 70000",
            "PORT, -1",
            "CAPACITY, notanumber",
            "CAPACITY, 0",
            "CAPACITY, -3",
            "DB_POOL_SIZE, notanumber",
            "DB_POOL_SIZE, 0",
            "IDEMPOTENCY_MAX_ENTRIES, notanumber",
            "IDEMPOTENCY_MAX_ENTRIES, 0",
            "OFFERING_ID, ' padded '",
            "BIND_ADDRESS, 'no such host.invalid'"
    })
    void invalidVariableFailsNamingTheVariableButNotTheValue(String name, String value) {
        Map<String, String> env = new HashMap<>();
        env.put(name, value + BAD);
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> AppConfig.fromEnv(env));
        assertTrue(e.getMessage().contains(name), e.getMessage());
        assertFalse(e.getMessage().contains(BAD), "message leaks the value");
        assertFalse(e.getMessage().contains(value.strip()), "message leaks the value");
    }

    @Test
    void migratorIsAbsentWhenNeitherVariableIsSetAndBlankCountsAsUnset() {
        assertTrue(AppConfig.fromEnv(Map.of()).migrator().isEmpty());
        assertTrue(AppConfig.fromEnv(Map.of("DB_MIGRATOR_USER", " ", "DB_MIGRATOR_PASSWORD", ""))
                .migrator().isEmpty());
    }

    @Test
    void migratorIsReadWhenBothVariablesAreSet() {
        AppConfig c = AppConfig.fromEnv(Map.of("DB_USER", "app", "DB_PASSWORD", "a",
                "DB_MIGRATOR_USER", "owner", "DB_MIGRATOR_PASSWORD", "m"));
        assertEquals("app", c.dbUser());
        assertEquals("a", c.dbPassword());
        assertEquals(new AppConfig.Migrator("owner", "m"), c.migrator().orElseThrow());
    }

    @ParameterizedTest
    @CsvSource({"DB_MIGRATOR_USER, DB_MIGRATOR_PASSWORD", "DB_MIGRATOR_PASSWORD, DB_MIGRATOR_USER"})
    void halfAMigratorSettingFailsNamingTheMissingVariableButNoValue(String set, String missing) {
        Map<String, String> env = Map.of(set, BAD);
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> AppConfig.fromEnv(env));
        assertTrue(e.getMessage().startsWith("Invalid configuration: " + missing + " is not set"), e.getMessage());
        assertFalse(e.getMessage().contains(BAD), "message leaks the value");
    }

    @Test
    void toStringDoesNotLeakTheMigratorCredentials() {
        AppConfig c = AppConfig.fromEnv(Map.of("DB_MIGRATOR_USER", BAD, "DB_MIGRATOR_PASSWORD", BAD));
        assertFalse(c.toString().contains(BAD));
        assertFalse(c.migrator().orElseThrow().toString().contains(BAD));
    }

    @Test
    void toStringDoesNotLeakPasswordOrUrl() {
        AppConfig c = AppConfig.fromEnv(Map.of("DB_PASSWORD", BAD, "DATABASE_URL", "jdbc:postgresql://h/" + BAD));
        assertFalse(c.toString().contains(BAD));
        assertTrue(c.toString().contains("postgresql"));
    }
}
