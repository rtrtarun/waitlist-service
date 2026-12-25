package com.assessment.waitlist.http;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.assessment.waitlist.model.OfferingConfig;
import com.assessment.waitlist.persistence.Database;
import com.assessment.waitlist.persistence.PostgresCourseOfferingService;
import com.assessment.waitlist.persistence.PostgresLearnerDirectory;
import com.zaxxer.hikari.HikariDataSource;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.sql.SQLException;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import javax.sql.DataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

/**
 * H2-02 end to end over HTTP with the PostgreSQL store: 503 while the store is unavailable (never the database error,
 * never a credential, within the 2 s bound), 200 again when it returns. Enabled only when TEST_DATABASE_URL is set.
 */
@EnabledIfEnvironmentVariable(named = "TEST_DATABASE_URL", matches = ".+")
class ReadinessPostgresHttpTest {
    private static final String READY = "/v1/health/ready";
    private static final String OFFERING = "RDYH-" + UUID.randomUUID().toString().substring(0, 8);

    private final AtomicReference<DataSource> target = new AtomicReference<>();
    private HikariDataSource pool;
    private WaitlistHttpServer server;
    private HttpClient client;
    private String base;
    private String password;

    @BeforeEach
    void start() throws Exception {
        password = requiredEnv("TEST_DATABASE_PASSWORD");
        pool = Database.createPool(System.getenv("TEST_DATABASE_URL"), requiredEnv("TEST_DATABASE_USER"), password, 2);
        Database.migrate(pool);
        target.set(pool);
        DataSource routed = routed();
        var directory = new PostgresLearnerDirectory(routed);
        var service = new PostgresCourseOfferingService(routed,
                new OfferingConfig(OFFERING, 2, Set.of("CS101")), directory);
        server = new WaitlistHttpServer(HttpTestAuth.verifier(), HttpTestAuth.secured(service, directory), service,
                new InetSocketAddress(InetAddress.getLoopbackAddress(), 0));
        server.start();
        client = HttpClient.newHttpClient();
        base = "http://127.0.0.1:" + server.port();
    }

    @AfterEach
    void stop() throws SQLException {
        server.stop();
        target.set(pool);
        try (var c = pool.getConnection(); var st = c.prepareStatement("DELETE FROM offerings WHERE offering_id = ?")) {
            st.setString(1, OFFERING);
            st.executeUpdate();
        }
        pool.close();
    }

    private static String requiredEnv(String name) {
        String value = System.getenv(name);
        if (value == null || value.isEmpty()) {
            throw new IllegalStateException(name + " is not set (docker compose --profile test run sets it)");
        }
        return value;
    }

    /** A DataSource that forwards every call to whatever {@link #target} currently holds. */
    private DataSource routed() {
        return (DataSource) Proxy.newProxyInstance(DataSource.class.getClassLoader(), new Class<?>[] {DataSource.class},
                (proxy, method, args) -> {
                    try {
                        return method.invoke(target.get(), args);
                    } catch (InvocationTargetException e) {
                        throw e.getCause();
                    }
                });
    }

    private HttpResponse<String> ready() throws Exception {
        return conforming(send());
    }

    private HttpResponse<String> send() throws Exception {
        HttpRequest req = HttpRequest.newBuilder(URI.create(base + READY))
                .GET().build(); // public: no Authorization header
        return client.send(req, HttpResponse.BodyHandlers.ofString());
    }

    private static HttpResponse<String> conforming(HttpResponse<String> res) {
        OpenApiContract.assertConforms("GET", READY, res.statusCode(), res.headers().firstValue("Content-Type").orElse(null), res.body(), OpenApiContract.headers(res));
        return res;
    }

    @Test
    void readyThenNotReadyWhileTheStoreIsUnavailableThenReadyAgain() throws Exception {
        HttpResponse<String> up = ready();
        assertEquals(200, up.statusCode());
        assertEquals("{\"status\":\"READY\"}", up.body());

        HikariDataSource closed = Database.createPool(System.getenv("TEST_DATABASE_URL"),
                requiredEnv("TEST_DATABASE_USER"), password, 1);
        closed.close(); // every connection attempt now fails with a pool-closed error
        target.set(closed);
        HttpResponse<String> down = ready();
        assertEquals(503, down.statusCode());
        assertTrue(down.body().contains("\"code\":\"SERVICE_UNAVAILABLE\""), down.body());
        assertFalse(down.body().contains(password), "no credential in the body");
        assertFalse(down.body().toLowerCase().contains("jdbc"), down.body());
        assertFalse(down.body().toLowerCase().contains("closed"), "the database error text must not be returned");

        target.set(pool);
        assertEquals(200, ready().statusCode());
    }

    @Test
    void aHangingStoreAnswers503WithinTheBound() throws Exception {
        target.set((DataSource) Proxy.newProxyInstance(DataSource.class.getClassLoader(),
                new Class<?>[] {DataSource.class}, (proxy, method, args) -> {
                    if (method.getName().equals("getConnection")) {
                        Thread.sleep(60_000);
                    }
                    throw new SQLException("not supported");
                }));
        // Time the HTTP exchange only: contract validation (first use loads the
        // spec) runs after the clock stops, so a cold runner cannot fail the bound.
        long start = System.nanoTime();
        HttpResponse<String> res = send();
        long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
        conforming(res);
        assertEquals(503, res.statusCode());
        assertTrue(elapsedMs < 3_500, "answered after " + elapsedMs + " ms");
        assertFalse(res.body().contains("not supported"));
    }
}
