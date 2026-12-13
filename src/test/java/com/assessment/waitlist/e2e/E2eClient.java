package com.assessment.waitlist.e2e;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import com.assessment.waitlist.api.CourseOfferingService;
import com.assessment.waitlist.api.LearnerRegistry;
import com.assessment.waitlist.http.OpenApiContract;
import com.assessment.waitlist.logging.RequestIds;
import com.assessment.waitlist.model.OfferingSnapshot;
import com.assessment.waitlist.service.CourseOfferingServiceTest;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpHeaders;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicLong;

/**
 * End-to-end client (test-strategy 6.7): {@code java.net.http} calls to the two API containers of the Compose
 * profile {@code e2e}, which share one PostgreSQL database. Every exchange passes through {@link #check}: the OpenAPI
 * contract ({@link OpenApiContract#assertConforms}) and the {@code X-Request-Id} rule. Also the reset helper, the
 * start-up wait and the parallel bursts. Learner ids and request ids carry a per-class prefix.
 *
 * <p>Configuration comes only from the environment that {@code scripts/e2e.sh} gives the {@code e2e} runner; a missing
 * variable fails with its name, never a value. Tokens never appear in a message.
 */
final class E2eClient {
    static final String OFFERING_ID = "E2E101";
    static final int CAPACITY = 3;
    static final String PREREQUISITE = "CS101";

    private static final Duration STARTUP_DEADLINE = Duration.ofSeconds(60);
    private static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(30);
    private static final long BURST_TIMEOUT_SECONDS = 120;
    private static final int MAX_RESET_ROUNDS = 5;
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final HttpClient HTTP = HttpClient.newBuilder()
            .version(HttpClient.Version.HTTP_1_1)
            .connectTimeout(Duration.ofSeconds(5))
            .build();
    /** Guarded by {@code E2eClient.class}: the start-up wait runs once per test JVM (once per phase). */
    private static boolean stackUp;

    /** The two API containers; one database behind both. */
    enum Api {
        ONE("E2E_BASE_URL"), TWO("E2E_BASE_URL_2");

        private final String variable;

        Api(String variable) {
            this.variable = variable;
        }

        String base() {
            String base = env(variable);
            return base.endsWith("/") ? base.substring(0, base.length() - 1) : base;
        }

        /** Worker or step {@code i} uses {@code ONE} when {@code i} is even and {@code TWO} when it is odd. */
        static Api alternate(int i) {
            return i % 2 == 0 ? ONE : TWO;
        }
    }

    /** One request. {@code toString} leaves the token out, so a failing assertion can never print it. */
    record Call(Api api, String token, String method, String pathAndQuery, String requestId) {
        @Override
        public String toString() {
            return method + " " + pathAndQuery + " on " + api + " (X-Request-Id " + requestId + ", "
                    + (token == null ? "no token" : "bearer token") + ")";
        }
    }

    /** One response to a {@link Call}. */
    record Reply(Call call, int status, HttpHeaders headers, String body) {
        String contentType() {
            return headers.firstValue("Content-Type").orElse(null);
        }

        JsonNode json() {
            try {
                return JSON.readTree(body);
            } catch (IOException e) {
                throw new AssertionError(this + ": body is not JSON", e);
            }
        }

        @Override
        public String toString() {
            return call + " -> " + status + " " + body;
        }
    }

    /** The parsed body of an enroll response, with its HTTP status. */
    record EnrollReply(int httpStatus, String status, String learnerId, Integer waitlistPosition,
                       List<String> missingPrerequisites) {
        static EnrollReply of(Reply reply) {
            JsonNode body = reply.json();
            return new EnrollReply(reply.status(), text(body, "status"), text(body, "learnerId"),
                    intOrNull(body, "waitlistPosition"), strings(body, "missingPrerequisites"));
        }

        boolean is(int http, String domainStatus) {
            return httpStatus == http && status.equals(domainStatus);
        }
    }

    /** The parsed body of a drop response, with its HTTP status. */
    record DropReply(int httpStatus, String status, String learnerId, String promotedLearnerId,
                     List<String> skippedLearnerIds) {
        static DropReply of(Reply reply) {
            JsonNode body = reply.json();
            return new DropReply(reply.status(), text(body, "status"), text(body, "learnerId"),
                    textOrNull(body, "promotedLearnerId"), strings(body, "skippedLearnerIds"));
        }

        boolean is(int http, String domainStatus) {
            return httpStatus == http && status.equals(domainStatus);
        }
    }

    private final String prefix;
    private final AtomicLong sequence = new AtomicLong();

    private E2eClient(String prefix) {
        this.prefix = prefix;
    }

    /** A client for one test class; waits (once per JVM, 60 s deadline) until both APIs answer {@code GET /v1/health}. */
    static E2eClient connect(String prefix) {
        E2eClient client = new E2eClient(prefix);
        client.awaitStack();
        return client;
    }

    /** A required environment variable; the message names it and never shows a value. */
    static String env(String name) {
        String value = System.getenv(name);
        if (value == null || value.isBlank()) {
            throw new IllegalStateException(name + " is not set: run the end-to-end suite with bash scripts/e2e.sh");
        }
        return value;
    }

    /** The learner id {@code <prefix>-<local>}. */
    String id(String local) {
        return prefix + "-" + local;
    }

    // ---- Exchanges ----

    /** A call carrying a fresh, safe {@code X-Request-Id} ({@code e2e-<prefix>-<n>}), which the response must echo. */
    Call call(Api api, String token, String method, String pathAndQuery) {
        return new Call(api, token, method, pathAndQuery, "e2e-" + prefix + "-" + sequence.incrementAndGet());
    }

    /** Sends and checks one exchange. */
    Reply send(Api api, String token, String method, String pathAndQuery) {
        return check(fire(call(api, token, method, pathAndQuery)));
    }

    /** As {@link #send}, with a chosen inbound {@code X-Request-Id} ({@code null} sends none). */
    Reply sendWithRequestId(Api api, String token, String method, String pathAndQuery, String requestId) {
        return check(fire(new Call(api, token, method, pathAndQuery, requestId)));
    }

    /** Sends the call and returns the reply unchecked; callers pass every reply to {@link #check}. */
    static Reply fire(Call call) {
        try {
            return exchange(call);
        } catch (IOException e) {
            throw new AssertionError(call + " failed: " + e.getClass().getSimpleName(), e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AssertionError(call + " was interrupted", e);
        }
    }

    private static Reply exchange(Call call) throws IOException, InterruptedException {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create(call.api().base() + call.pathAndQuery()))
                .timeout(REQUEST_TIMEOUT)
                .method(call.method(), HttpRequest.BodyPublishers.noBody());
        if (call.token() != null) {
            request.header("Authorization", "Bearer " + call.token());
        }
        if (call.requestId() != null) {
            request.header(RequestIds.HEADER, call.requestId());
        }
        HttpResponse<String> response =
                HTTP.send(request.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        return new Reply(call, response.statusCode(), response.headers(), response.body());
    }

    /**
     * The one check every exchange passes. The request id: exactly one {@code X-Request-Id} on the response, equal to
     * the inbound id when that was safe, otherwise a generated id of the safe shape that is not the inbound value.
     * Then the OpenAPI contract: path, method, status, media type, body schema, and the declared {@code X-Request-Id}
     * and {@code WWW-Authenticate} headers.
     */
    static Reply check(Reply reply) {
        Call call = reply.call();
        List<String> ids = reply.headers().allValues(RequestIds.HEADER);
        assertEquals(1, ids.size(), call + ": exactly one X-Request-Id expected on the response, got " + ids);
        String echoed = ids.get(0);
        String inbound = call.requestId();
        if (inbound != null && RequestIds.SAFE.matcher(inbound).matches()) {
            assertEquals(inbound, echoed, call + ": a safe inbound X-Request-Id must be echoed");
        } else {
            assertTrue(RequestIds.SAFE.matcher(echoed).matches(), call + ": generated X-Request-Id has an unsafe shape");
            assertNotEquals(inbound, echoed, call + ": an unsafe inbound X-Request-Id must not be echoed");
        }
        Map<String, String> declaredHeaders = new LinkedHashMap<>();
        declaredHeaders.put(RequestIds.HEADER, echoed);
        reply.headers().firstValue("WWW-Authenticate").ifPresent(v -> declaredHeaders.put("WWW-Authenticate", v));
        OpenApiContract.assertConforms(call.method(), call.pathAndQuery(), reply.status(), reply.contentType(),
                reply.body(), declaredHeaders);
        return reply;
    }

    /**
     * Fires every call at the same moment, one thread each: the threads are started (and the tokens minted) first,
     * then released together by one latch. Returns the replies in call order, each checked afterwards on this thread.
     */
    static List<Reply> burst(List<Call> calls) {
        ExecutorService pool = Executors.newFixedThreadPool(calls.size());
        CountDownLatch ready = new CountDownLatch(calls.size());
        CountDownLatch start = new CountDownLatch(1);
        try {
            List<Future<Reply>> futures = new ArrayList<>();
            for (Call call : calls) {
                futures.add(pool.submit(() -> {
                    ready.countDown();
                    start.await();
                    return fire(call);
                }));
            }
            assertTrue(ready.await(30, TimeUnit.SECONDS), "burst threads did not start");
            start.countDown();
            List<Reply> replies = new ArrayList<>();
            for (Future<Reply> future : futures) {
                replies.add(future.get(BURST_TIMEOUT_SECONDS, TimeUnit.SECONDS));
            }
            replies.forEach(E2eClient::check);
            return replies;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AssertionError("burst interrupted", e);
        } catch (ExecutionException | TimeoutException e) {
            throw new AssertionError("burst failed: " + e.getClass().getSimpleName(), e);
        } finally {
            pool.shutdownNow();
        }
    }

    // ---- Domain calls ----

    static String enrollmentPath(String learnerId) {
        return "/v1/offering/enrollments/" + segment(learnerId);
    }

    /** The admin stores {@code learnerId} with exactly these completed courses (none when empty): 200. */
    void putLearner(Api api, String learnerId, String... completedCourses) {
        String path = "/v1/learners/" + segment(learnerId) + (completedCourses.length == 0 ? ""
                : "?completedCourses=" + URLEncoder.encode(String.join(",", completedCourses), StandardCharsets.UTF_8));
        Reply reply = send(api, E2eTokens.admin(), "PUT", path);
        assertEquals(200, reply.status(), reply.toString());
        assertEquals(learnerId, text(reply.json(), "learnerId"), reply.toString());
        assertEquals(Set.of(completedCourses), Set.copyOf(strings(reply.json(), "completedCourses")), reply.toString());
    }

    EnrollReply enroll(Api api, String token, String learnerId) {
        return EnrollReply.of(send(api, token, "PUT", enrollmentPath(learnerId)));
    }

    DropReply drop(Api api, String token, String learnerId) {
        return DropReply.of(send(api, token, "DELETE", enrollmentPath(learnerId)));
    }

    /** The learner enrolls themselves (a LEARNER token whose subject is the id). */
    EnrollReply enrollSelf(Api api, String learnerId) {
        return enroll(api, E2eTokens.learner(learnerId), learnerId);
    }

    /** The learner drops themselves. */
    DropReply dropSelf(Api api, String learnerId) {
        return drop(api, E2eTokens.learner(learnerId), learnerId);
    }

    /** The offering as the admin sees it through {@code api}. */
    OfferingSnapshot snapshot(Api api) {
        Reply reply = send(api, E2eTokens.admin(), "GET", "/v1/offering");
        assertEquals(200, reply.status(), reply.toString());
        return snapshotOf(reply);
    }

    /** The snapshot read through both APIs, which must agree: they share one database. */
    OfferingSnapshot agreedSnapshot() {
        OfferingSnapshot one = snapshot(Api.ONE);
        assertEquals(one, snapshot(Api.TWO), "both API instances must see the same offering");
        return one;
    }

    /**
     * Reset helper (test-strategy 6.7): empties the offering through the API as the admin. Drops every waitlisted
     * learner first (so no drop promotes anyone), then every enrolled learner, and repeats until both lists are empty.
     * Ends by checking the empty offering through both instances. Learner records stay (there is no delete route);
     * the per-class id prefix keeps classes apart.
     */
    void reset() {
        String admin = E2eTokens.admin();
        for (int round = 0; round < MAX_RESET_ROUNDS; round++) {
            OfferingSnapshot s = snapshot(Api.ONE);
            if (s.enrolledIds().isEmpty() && s.waitlistIds().isEmpty()) {
                OfferingSnapshot empty = new OfferingSnapshot(OFFERING_ID, CAPACITY, List.of(), List.of(), CAPACITY);
                assertEquals(empty, s, "reset: the offering is not the empty " + OFFERING_ID);
                assertEquals(empty, snapshot(Api.TWO), "reset: the second instance does not see the empty offering");
                return;
            }
            for (String learnerId : s.waitlistIds()) {
                DropReply d = drop(Api.ONE, admin, learnerId);
                assertTrue(d.is(200, "REMOVED_FROM_WAITLIST") || d.is(404, "NOT_ENROLLED"), "reset: " + d);
            }
            for (String learnerId : s.enrolledIds()) {
                DropReply d = drop(Api.ONE, admin, learnerId);
                assertTrue(d.is(200, "DROPPED") || d.is(404, "NOT_ENROLLED"), "reset: " + d);
            }
        }
        fail("reset: the offering is still not empty after " + MAX_RESET_ROUNDS + " rounds");
    }

    // ---- Assertions ----

    /** A problem+json error with this status and code. */
    static void assertProblem(Reply reply, int status, String code) {
        assertEquals(status, reply.status(), reply.toString());
        assertNotNull(reply.contentType(), reply.toString());
        assertTrue(reply.contentType().startsWith("application/problem+json"), reply.toString());
        assertEquals(code, text(reply.json(), "code"), reply.toString());
        assertEquals(status, reply.json().path("status").asInt(), reply.toString());
    }

    /**
     * The shared suite's invariants (test-strategy 4.4: one helper per concern), plus the open-seat rule: a seat may be
     * open only while nobody eligible waits. {@code ineligible} is the set of waitlisted learners who are not eligible.
     */
    static void assertConsistent(OfferingSnapshot s, Set<String> ineligible) {
        SharedAssertions.invariants(s);
        if (s.availableSeats() > 0) {
            assertTrue(ineligible.containsAll(s.waitlistIds()), "seat open while an eligible learner waits: " + s);
        }
    }

    // ---- Parsing (strict: a missing field fails, it never defaults) ----

    static OfferingSnapshot snapshotOf(Reply reply) {
        JsonNode body = reply.json();
        return new OfferingSnapshot(text(body, "offeringId"), integer(body, "capacity"),
                strings(body, "enrolledIds"), strings(body, "waitlistIds"), integer(body, "availableSeats"));
    }

    private static JsonNode field(JsonNode body, String name) {
        JsonNode node = body.get(name);
        if (node == null) {
            throw new AssertionError("response field " + name + " is missing: " + body);
        }
        return node;
    }

    static String text(JsonNode body, String name) {
        JsonNode node = field(body, name);
        assertTrue(node.isTextual(), name + " is not a string: " + body);
        return node.asText();
    }

    private static String textOrNull(JsonNode body, String name) {
        JsonNode node = field(body, name);
        return node.isNull() ? null : text(body, name);
    }

    private static int integer(JsonNode body, String name) {
        JsonNode node = field(body, name);
        assertTrue(node.isInt(), name + " is not an integer: " + body);
        return node.asInt();
    }

    private static Integer intOrNull(JsonNode body, String name) {
        JsonNode node = field(body, name);
        return node.isNull() ? null : integer(body, name);
    }

    static List<String> strings(JsonNode body, String name) {
        JsonNode node = field(body, name);
        assertTrue(node.isArray(), name + " is not an array: " + body);
        List<String> values = new ArrayList<>();
        node.forEach(item -> {
            assertTrue(item.isTextual(), name + " has a non-string item: " + body);
            values.add(item.asText());
        });
        return values;
    }

    /** A path segment: percent-encoded, with a space as {@code %20} ({@code +} is literal in paths). */
    private static String segment(String learnerId) {
        return URLEncoder.encode(learnerId, StandardCharsets.UTF_8).replace("+", "%20");
    }

    // ---- Start-up ----

    private void awaitStack() {
        synchronized (E2eClient.class) {
            if (stackUp) {
                return;
            }
            long deadline = System.nanoTime() + STARTUP_DEADLINE.toNanos();
            for (Api api : Api.values()) {
                awaitHealth(api, deadline);
            }
            stackUp = true;
        }
    }

    /** Polls {@code GET /v1/health} until 200 or the deadline (test-strategy 4.1: polling with a deadline, start-up only). */
    private void awaitHealth(Api api, long deadline) {
        while (true) {
            Call call = call(api, null, "GET", "/v1/health");
            try {
                Reply reply = exchange(call);
                if (reply.status() == 200) {
                    check(reply);
                    return;
                }
            } catch (IOException e) {
                // not listening yet
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new AssertionError("interrupted while waiting for " + api, e);
            }
            if (System.nanoTime() - deadline > 0) {
                fail(api + " (" + api.variable + ") did not answer GET /v1/health within " + STARTUP_DEADLINE.toSeconds()
                        + " s: start the stack with bash scripts/e2e.sh");
            }
            try {
                TimeUnit.MILLISECONDS.sleep(500);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new AssertionError("interrupted while waiting for " + api, e);
            }
        }
    }

    /**
     * Gives the e2e suite the shared suite's {@code assertInvariants} without running the shared suite: JUnit never
     * discovers a private nested class (same holder as in {@code PostgresPersistenceTest}).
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
