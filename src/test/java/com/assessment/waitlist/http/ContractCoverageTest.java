package com.assessment.waitlist.http;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.assessment.waitlist.api.CourseOfferingService;
import com.assessment.waitlist.api.LearnerRegistry;
import com.assessment.waitlist.model.OfferingConfig;
import com.assessment.waitlist.service.InMemoryCourseOfferingService;
import com.assessment.waitlist.service.InMemoryLearnerDirectory;
import java.lang.reflect.Proxy;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import org.junit.jupiter.api.Test;

/**
 * Contract checks (test-strategy 6.5): the file is valid, its examples hold, the hook rejects bad responses,
 * and every documented (method, path, status) is produced by exactly one scenario below.
 * Documented exclusion: the JDK server's HTML 400 for malformed percent-escapes (security-design 5.5), which
 * is produced before the application handler runs and so cannot be matched against the file.
 */
class ContractCoverageTest {

    // ---- spec validity, examples, negative self-test ----

    @Test
    void specIsValidOpenApi() {
        assertEquals(java.util.List.of(), OpenApiContract.specErrors());
    }

    @Test
    void everyExampleValidatesAgainstItsSchema() {
        assertEquals(java.util.List.of(), OpenApiContract.exampleViolations(OpenApiContract.specText()));
    }

    @Test
    void exampleCheckRejectsAnExampleThatBreaksItsSchema() {
        String bad = """
                openapi: 3.0.3
                info: {title: t, version: '1'}
                paths: {}
                components:
                  schemas:
                    Kind:
                      type: string
                      enum: [A, B]
                      example: C
                """;
        assertFalse(OpenApiContract.exampleViolations(bad).isEmpty());
    }

    @Test
    void hookRejectsResponseWithValueOutsideSchemaEnum() {
        assertThrows(AssertionError.class, () -> OpenApiContract.assertConforms(
                "GET", "/v1/health", 200, "application/json", "{\"status\":\"BOGUS\"}", OpenApiContract.WITH_REQUEST_ID));
    }

    @Test
    void hookRejectsProblemBodySentAsApplicationJson() {
        String problem = "{\"type\":\"about:blank\",\"title\":\"Not Found\",\"status\":404}";
        assertThrows(AssertionError.class, () -> OpenApiContract.assertConforms(
                "PUT", "/v1/offering/enrollments/s1", 404, "application/json", problem, OpenApiContract.WITH_REQUEST_ID));
    }

    @Test
    void hookRejectsWrongContentTypeAndUndocumentedStatus() {
        assertThrows(AssertionError.class, () -> OpenApiContract.assertConforms(
                "GET", "/v1/health", 200, "text/plain", "{\"status\":\"UP\"}", OpenApiContract.WITH_REQUEST_ID));
        assertThrows(AssertionError.class, () -> OpenApiContract.assertConforms(
                "GET", "/v1/health", 418, "application/json", "{\"status\":\"UP\"}", OpenApiContract.WITH_REQUEST_ID));
    }

    @Test
    void hookAcceptsAConformingResponse() {
        OpenApiContract.assertConforms("GET", "/v1/health", 200, "application/json; charset=utf-8", "{\"status\":\"UP\"}",
                OpenApiContract.WITH_REQUEST_ID);
    }

    @Test
    void hookRejectsAResponseWithoutOrWithAMalformedRequestId() {
        assertThrows(AssertionError.class, () -> OpenApiContract.assertConforms(
                "GET", "/v1/health", 200, "application/json; charset=utf-8", "{\"status\":\"UP\"}", java.util.Map.of()));
        assertThrows(AssertionError.class, () -> OpenApiContract.assertConforms(
                "GET", "/v1/health", 200, "application/json; charset=utf-8", "{\"status\":\"UP\"}",
                java.util.Map.of("X-Request-Id", "bad id")));
    }

    // ---- coverage: one scenario per documented (method, path, status) ----

    private static final String ENROLL = "/v1/offering/enrollments/{learnerId}";
    private static final String WAITLIST = "/v1/offering/waitlist";
    private static final String SUMMARY = "/v1/offering/summary";
    private static final String PROMOTIONS = "/v1/offering/promotions";
    private static final String CAPACITY = "/v1/offering/capacity";

    private record Fixture(WaitlistHttpServer server, HttpClient client, String base) {
        /** Sends the request as an admin and requires the response to conform to the contract and carry the status. */
        void expect(int status, String method, String path) throws Exception {
            exchange(status, method, path, null, HttpTestAuth.admin());
        }

        /** Same, with an explicit bearer token (null sends no Authorization header). */
        void expectAs(String token, int status, String method, String path) throws Exception {
            exchange(status, method, path, null, token);
        }

        /** For a blank or empty learnerId: the request is invalid by the spec itself, so only the response is validated. */
        void expectInvalidId(int status, String method, String path, String template) throws Exception {
            exchange(status, method, path, template, HttpTestAuth.admin());
        }

        /** As an admin with one fixed Idempotency-Key; {@code query} is not part of the documented operation. */
        void expectKeyed(int status, String method, String path, String query) throws Exception {
            HttpRequest req = HttpRequest.newBuilder(URI.create(base + path + query))
                    .method(method, HttpRequest.BodyPublishers.noBody())
                    .header("Authorization", "Bearer " + HttpTestAuth.admin())
                    .header("Idempotency-Key", "contract-key")
                    .build();
            HttpResponse<String> res = client.send(req, HttpResponse.BodyHandlers.ofString());
            OpenApiContract.assertConforms(method, path, res.statusCode(),
                    res.headers().firstValue("Content-Type").orElse(null), res.body(), OpenApiContract.headers(res));
            assertEquals(status, res.statusCode(), method + " " + path + query);
        }

        private void exchange(int status, String method, String path, String invalidRequestTemplate, String token)
                throws Exception {
            HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(base + path))
                    .method(method, HttpRequest.BodyPublishers.noBody());
            if (token != null) {
                builder.header("Authorization", "Bearer " + token);
            }
            HttpRequest req = builder.build();
            HttpResponse<String> res = client.send(req, HttpResponse.BodyHandlers.ofString());
            String type = res.headers().firstValue("Content-Type").orElse(null);
            if (invalidRequestTemplate == null) {
                OpenApiContract.assertConforms(method, path, res.statusCode(), type, res.body(), OpenApiContract.headers(res));
            } else {
                OpenApiContract.assertInvalidRequestResponseConforms(method, invalidRequestTemplate, res.statusCode(), type, res.body(), OpenApiContract.headers(res));
            }
            assertEquals(status, res.statusCode(), method + " " + path);
        }
    }

    private static Fixture start(CourseOfferingService service, LearnerRegistry directory, boolean storeReady) throws Exception {
        var server = new WaitlistHttpServer(HttpTestAuth.verifier(), HttpTestAuth.secured(service, directory),
                () -> storeReady, new InetSocketAddress(InetAddress.getLoopbackAddress(), 0));
        server.start();
        return new Fixture(server, HttpClient.newHttpClient(), "http://127.0.0.1:" + server.port());
    }


    @FunctionalInterface
    private interface Scenario {
        void run(Fixture f) throws Exception;
    }

    private static void run(Scenario scenario, boolean failing) throws Exception {
        InMemoryLearnerDirectory directory = new InMemoryLearnerDirectory();
        CourseOfferingService service = new InMemoryCourseOfferingService(
                new OfferingConfig("CS201", 2, Set.of("CS101")), directory);
        LearnerRegistry registry = directory;
        if (failing) {
            service = throwing(CourseOfferingService.class);
            registry = throwing(LearnerRegistry.class);
        }
        Fixture f = start(service, registry, !failing); // the failing fixture is also a store that is not ready
        try {
            scenario.run(f);
        } finally {
            f.server().stop();
        }
    }

    @SuppressWarnings("unchecked")
    private static <T> T throwing(Class<T> type) {
        return (T) Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[] {type}, (proxy, method, args) -> {
            throw new IllegalStateException("injected failure");
        });
    }

    private static void learners(Fixture f, String... ids) throws Exception {
        for (String id : ids) {
            f.expect(200, "PUT", "/v1/learners/" + id + "?completedCourses=CS101");
        }
    }

    private static Map<String, Scenario> scenarios() {
        Map<String, Scenario> m = new TreeMap<>();
        m.put("GET /v1/health 200", f -> f.expect(200, "GET", "/v1/health"));
        m.put("GET /v1/openapi.yaml 200", f -> f.expect(200, "GET", "/v1/openapi.yaml"));
        m.put("GET /v1/health/ready 200", f -> f.expect(200, "GET", "/v1/health/ready"));
        m.put("GET /v1/offering 200", f -> f.expect(200, "GET", "/v1/offering"));
        for (String[] r : new String[][] {{"GET", "/v1/offering"}, {"GET", WAITLIST}, {"GET", SUMMARY},
                {"GET", "/v1/offering/enrollments/s1"}, {"PUT", "/v1/offering/enrollments/s1"}, {"DELETE", "/v1/offering/enrollments/s1"},
                {"PUT", "/v1/learners/a"}, {"POST", PROMOTIONS}, {"PUT", CAPACITY + "?capacity=3"}}) {
            String template = r[1].replace("/s1", "/{learnerId}").replace("/learners/a", "/learners/{learnerId}")
                    .replace("?capacity=3", "");
            m.put(r[0] + " " + template + " 401", f -> f.expectAs(null, 401, r[0], r[1]));
        }
        m.put("GET /v1/offering 403", f -> f.expectAs(HttpTestAuth.token("a", "LEARNER"), 403, "GET", "/v1/offering"));
        m.put("GET " + WAITLIST + " 200", f -> {
            learners(f, "s1", "s2", "s3", "s4");
            for (String id : new String[] {"s1", "s2"}) {
                f.expect(201, "PUT", "/v1/offering/enrollments/" + id);
            }
            for (String id : new String[] {"s3", "s4"}) {
                f.expect(202, "PUT", "/v1/offering/enrollments/" + id);
            }
            f.expect(200, "GET", WAITLIST + "?limit=1"); // a page with a cursor
            f.expect(200, "GET", WAITLIST + "?after=0&limit=100"); // the last page: nextAfter is null
        });
        m.put("GET " + WAITLIST + " 400", f -> f.expectInvalidId(400, "GET", WAITLIST + "?limit=0", WAITLIST));
        m.put("GET " + WAITLIST + " 403", f -> f.expectAs(HttpTestAuth.token("a", "LEARNER"), 403, "GET", WAITLIST));
        m.put("GET " + SUMMARY + " 200", f -> f.expect(200, "GET", SUMMARY));
        m.put("GET " + SUMMARY + " 403", f -> f.expectAs(HttpTestAuth.token("a", "LEARNER"), 403, "GET", SUMMARY));
        m.put("GET " + ENROLL + " 200", f -> f.expect(200, "GET", "/v1/offering/enrollments/s1"));
        m.put("GET " + ENROLL + " 400", f -> f.expectInvalidId(400, "GET", "/v1/offering/enrollments/%20", ENROLL));
        m.put("GET " + ENROLL + " 403", f -> f.expectAs(HttpTestAuth.token("a", "LEARNER"), 403, "GET", "/v1/offering/enrollments/b"));
        m.put("PUT " + ENROLL + " 403", f -> f.expectAs(HttpTestAuth.token("a", "LEARNER"), 403, "PUT", "/v1/offering/enrollments/b"));
        m.put("DELETE " + ENROLL + " 403", f -> f.expectAs(HttpTestAuth.token("a", "LEARNER"), 403, "DELETE", "/v1/offering/enrollments/b"));
        m.put("PUT /v1/learners/{learnerId} 403", f -> f.expectAs(HttpTestAuth.token("r", "REGISTRAR"), 403, "PUT", "/v1/learners/a"));
        m.put("PUT /v1/learners/{learnerId} 200", f -> f.expect(200, "PUT", "/v1/learners/a?completedCourses=CS101,MATH100"));
        m.put("PUT /v1/learners/{learnerId} 400", f -> f.expect(400, "PUT", "/v1/learners/%20x"));
        m.put("PUT " + ENROLL + " 201", f -> {
            learners(f, "s1");
            f.expect(201, "PUT", "/v1/offering/enrollments/s1");
        });
        m.put("PUT " + ENROLL + " 202", f -> {
            learners(f, "s1", "s2", "s3");
            f.expect(201, "PUT", "/v1/offering/enrollments/s1");
            f.expect(201, "PUT", "/v1/offering/enrollments/s2");
            f.expect(202, "PUT", "/v1/offering/enrollments/s3");
        });
        m.put("PUT " + ENROLL + " 400", f -> f.expect(400, "PUT", "/v1/offering/enrollments/%20s1%20"));
        m.put("PUT " + ENROLL + " 404", f -> f.expect(404, "PUT", "/v1/offering/enrollments/ghost"));
        m.put("PUT " + ENROLL + " 409", f -> {
            learners(f, "s1");
            f.expect(201, "PUT", "/v1/offering/enrollments/s1");
            f.expect(409, "PUT", "/v1/offering/enrollments/s1");
        });
        m.put("PUT " + ENROLL + " 422", f -> {
            f.expect(200, "PUT", "/v1/learners/weak");
            f.expect(422, "PUT", "/v1/offering/enrollments/weak");
            // the other 422 of this operation, as problem+json: a key reused with another request
            f.expectKeyed(422, "PUT", "/v1/offering/enrollments/weak", "");
            f.expectKeyed(422, "PUT", "/v1/offering/enrollments/weak", "?x=1");
        });
        m.put("DELETE " + ENROLL + " 200", f -> {
            learners(f, "s1");
            f.expect(201, "PUT", "/v1/offering/enrollments/s1");
            f.expect(200, "DELETE", "/v1/offering/enrollments/s1");
        });
        m.put("DELETE " + ENROLL + " 400", f -> f.expectInvalidId(400, "DELETE", "/v1/offering/enrollments/%20", ENROLL));
        m.put("DELETE " + ENROLL + " 404", f -> f.expect(404, "DELETE", "/v1/offering/enrollments/never"));
        m.put("DELETE " + ENROLL + " 422", f -> {
            f.expectKeyed(404, "DELETE", "/v1/offering/enrollments/never", "");
            f.expectKeyed(422, "DELETE", "/v1/offering/enrollments/never", "?x=1"); // same key, another request
        });
        m.put("POST " + PROMOTIONS + " 200", f -> {
            learners(f, "s1", "s2", "s3");
            f.expect(201, "PUT", "/v1/offering/enrollments/s1");
            f.expect(201, "PUT", "/v1/offering/enrollments/s2");
            f.expect(202, "PUT", "/v1/offering/enrollments/s3");
            f.expect(200, "POST", PROMOTIONS); // no open seat: an empty list
        });
        m.put("POST " + PROMOTIONS + " 403", f -> f.expectAs(HttpTestAuth.token("a", "LEARNER"), 403, "POST", PROMOTIONS));
        m.put("PUT " + CAPACITY + " 200", f -> {
            learners(f, "s1", "s2", "s3");
            f.expect(201, "PUT", "/v1/offering/enrollments/s1");
            f.expect(201, "PUT", "/v1/offering/enrollments/s2");
            f.expect(202, "PUT", "/v1/offering/enrollments/s3");
            f.expect(200, "PUT", CAPACITY + "?capacity=3"); // CHANGED, s3 promoted
            f.expect(200, "PUT", CAPACITY + "?capacity=3"); // UNCHANGED
        });
        m.put("PUT " + CAPACITY + " 400", f -> f.expectInvalidId(400, "PUT", CAPACITY + "?capacity=0", CAPACITY));
        m.put("PUT " + CAPACITY + " 403", f -> f.expectAs(HttpTestAuth.token("r", "REGISTRAR"), 403, "PUT",
                CAPACITY + "?capacity=3"));
        m.put("PUT " + CAPACITY + " 409", f -> {
            learners(f, "s1", "s2");
            f.expect(201, "PUT", "/v1/offering/enrollments/s1");
            f.expect(201, "PUT", "/v1/offering/enrollments/s2");
            f.expect(409, "PUT", CAPACITY + "?capacity=1");
        });
        return m;
    }

    /** 500 scenarios (documented) run against a service whose every call throws. */
    private static Map<String, Scenario> failureScenarios() {
        Map<String, Scenario> m = new TreeMap<>();
        m.put("GET " + ENROLL + " 500", f -> f.expect(500, "GET", "/v1/offering/enrollments/s1"));
        m.put("PUT " + ENROLL + " 500", f -> f.expect(500, "PUT", "/v1/offering/enrollments/s1"));
        m.put("DELETE " + ENROLL + " 500", f -> f.expect(500, "DELETE", "/v1/offering/enrollments/s1"));
        m.put("PUT /v1/learners/{learnerId} 500", f -> f.expect(500, "PUT", "/v1/learners/a"));
        m.put("GET /v1/offering 500", f -> f.expect(500, "GET", "/v1/offering"));
        m.put("GET " + WAITLIST + " 500", f -> f.expect(500, "GET", WAITLIST));
        m.put("GET " + SUMMARY + " 500", f -> f.expect(500, "GET", SUMMARY));
        m.put("POST " + PROMOTIONS + " 500", f -> f.expect(500, "POST", PROMOTIONS));
        m.put("PUT " + CAPACITY + " 500", f -> f.expect(500, "PUT", CAPACITY + "?capacity=3"));
        m.put("GET /v1/health/ready 503", f -> f.expect(503, "GET", "/v1/health/ready"));
        return m;
    }

    @Test
    void everyDocumentedMethodPathStatusHasExactlyOneScenario() throws Exception {
        Set<String> documented = OpenApiContract.documentedTriples();
        Set<String> scenarioKeys = new TreeSet<>(scenarios().keySet());
        scenarioKeys.addAll(failureScenarios().keySet());
        assertEquals(documented, scenarioKeys,
                "documented triples without a scenario, or scenarios for undocumented triples");

        // Each scenario's exchanges are validated by Fixture.expect, so an undocumented response fails here.
        for (var e : scenarios().entrySet()) {
            run(e.getValue(), false);
        }
        // 500 scenarios: every service call throws; the server must answer with a conforming problem+json 500.
        for (var e : failureScenarios().entrySet()) {
            run(e.getValue(), true);
        }
        assertTrue(documented.size() >= 16, "spec unexpectedly small: " + documented);
    }
}
