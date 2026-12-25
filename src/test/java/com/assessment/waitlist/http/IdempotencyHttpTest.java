package com.assessment.waitlist.http;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.assessment.waitlist.api.CourseOfferingService;
import com.assessment.waitlist.model.OfferingConfig;
import com.assessment.waitlist.service.InMemoryCourseOfferingService;
import com.assessment.waitlist.service.InMemoryLearnerDirectory;
import java.io.IOException;
import java.lang.reflect.Proxy;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** The Idempotency-Key header over HTTP (H2-07). */
class IdempotencyHttpTest {
    private static final String ENROLL = "/v1/offering/enrollments/{learnerId}";
    private InMemoryCourseOfferingService service;
    private InMemoryLearnerDirectory directory;
    private WaitlistHttpServer server;
    private final HttpClient client = HttpClient.newHttpClient();
    private final String admin = HttpTestAuth.admin();

    @BeforeEach
    void start() throws IOException {
        directory = new InMemoryLearnerDirectory();
        service = new InMemoryCourseOfferingService(new OfferingConfig("CS201", 1, Set.of("CS101")), directory);
        directory.registerLearner("a", Set.of("CS101"));
        directory.registerLearner("b", Set.of("CS101"));
        server = serve(service);
    }

    @AfterEach
    void stop() {
        server.stop();
    }

    private WaitlistHttpServer serve(CourseOfferingService offering) throws IOException {
        var s = new WaitlistHttpServer(HttpTestAuth.verifier(), HttpTestAuth.secured(offering, directory),
                new InetSocketAddress(InetAddress.getLoopbackAddress(), 0));
        s.start();
        return s;
    }

    private HttpResponse<String> send(String token, String method, String path, String... keys) throws Exception {
        HttpRequest.Builder b = HttpRequest
                .newBuilder(URI.create("http://127.0.0.1:" + server.port() + path))
                .method(method, HttpRequest.BodyPublishers.noBody())
                .header("Authorization", "Bearer " + token);
        for (String key : keys) {
            b.header("Idempotency-Key", key);
        }
        return client.send(b.build(), HttpResponse.BodyHandlers.ofString());
    }

    private static String type(HttpResponse<String> res) {
        return res.headers().firstValue("Content-Type").orElse(null);
    }

    /** A request that is valid by the spec, checked against it. */
    private HttpResponse<String> call(int status, String token, String method, String path, String... keys)
            throws Exception {
        HttpResponse<String> res = send(token, method, path, keys);
        OpenApiContract.assertConforms(method, path, res.statusCode(), type(res), res.body(),
                OpenApiContract.headers(res));
        assertEquals(status, res.statusCode(), res.body());
        return res;
    }

    @Test
    void replayIsIdenticalAndAStaleRetryAfterADropDoesNotReEnroll() throws Exception {
        String path = "/v1/offering/enrollments/a";
        HttpResponse<String> first = call(201, admin, "PUT", path, "k1");
        HttpResponse<String> again = call(201, admin, "PUT", path, "k1");
        assertEquals(first.body(), again.body());
        assertEquals(type(first), type(again));

        HttpResponse<String> dropped = call(200, admin, "DELETE", path, "k1"); // another method: another scope
        HttpResponse<String> stale = call(201, admin, "PUT", path, "k1");

        assertEquals(first.body(), stale.body());
        assertEquals(List.of(), service.getSnapshot().enrolledIds());
        assertEquals(dropped.body(), call(200, admin, "DELETE", path, "k1").body());
    }

    @Test
    void unsuccessfulOutcomesAreReplayedWithTheirStatus() throws Exception {
        String path = "/v1/offering/enrollments/late";
        HttpResponse<String> notFound = call(404, admin, "PUT", path, "k1");
        directory.registerLearner("late", Set.of("CS101"));

        assertEquals(notFound.body(), call(404, admin, "PUT", path, "k1").body());
        call(201, admin, "PUT", path, "k2");
    }

    @Test
    void aDifferentRequestWithTheSameKeyGets422AndChangesNothing() throws Exception {
        String path = "/v1/offering/enrollments/a";
        call(201, admin, "PUT", path, "k1");

        for (String method : new String[] {"PUT", "DELETE"}) {
            if (method.equals("DELETE")) {
                call(200, admin, "DELETE", path, "k1");
            }
            HttpResponse<String> res = send(admin, method, path + "?x=1", "k1");
            assertEquals(422, res.statusCode());
            OpenApiContract.assertInvalidRequestResponseConforms(method, ENROLL, res.statusCode(), type(res),
                    res.body(), OpenApiContract.headers(res));
            assertTrue(res.body().contains("\"code\":\"IDEMPOTENCY_KEY_REUSED\""));
            assertTrue(res.body().contains(WaitlistHttpServer.KEY_REUSED_DETAIL));
            assertTrue(!res.body().contains("k1"), "the key is never echoed");
        }
    }

    @Test
    void anInvalidOrRepeatedKeyGets400AndNothingRuns() throws Exception {
        for (String[] keys : new String[][] {{""}, {"has space"}, {"x".repeat(256)}, {"k1", "k2"}, {"k1", "k1"}}) {
            for (String method : new String[] {"PUT", "DELETE"}) {
                HttpResponse<String> res = send(admin, method, "/v1/offering/enrollments/a", keys);
                assertEquals(400, res.statusCode(), String.join("|", keys));
                OpenApiContract.assertInvalidRequestResponseConforms(method, ENROLL, res.statusCode(), type(res),
                        res.body(), OpenApiContract.headers(res));
                assertTrue(res.body().contains(WaitlistHttpServer.INVALID_KEY_DETAIL));
            }
        }
        assertEquals(List.of(), service.getSnapshot().enrolledIds());
        call(201, admin, "PUT", "/v1/offering/enrollments/a", "x".repeat(255));
    }

    @Test
    void theStatusRouteIgnoresTheKeyAndAlwaysReadsTheCurrentState() throws Exception {
        String path = "/v1/offering/enrollments/a";
        String before = call(200, admin, "GET", path, "k1").body();
        call(201, admin, "PUT", path, "k1");

        assertTrue(!before.equals(call(200, admin, "GET", path, "k1").body()), "a GET is never replayed");
        assertEquals(200, send(admin, "GET", path, "has space").statusCode(), "nor is its header checked");
    }

    @Test
    void withoutAKeyNothingChanges() throws Exception {
        call(201, admin, "PUT", "/v1/offering/enrollments/a");
        call(409, admin, "PUT", "/v1/offering/enrollments/a");
        call(200, admin, "DELETE", "/v1/offering/enrollments/a");
        call(404, admin, "DELETE", "/v1/offering/enrollments/a");
    }

    @Test
    void permissionIsCheckedBeforeTheKey() throws Exception {
        String learner = HttpTestAuth.token("b", "LEARNER");
        for (String[] keys : new String[][] {{"has space"}, {""}, {"k1", "k2"}}) {
            for (String method : new String[] {"PUT", "DELETE"}) {
                assertEquals(403, send(learner, method, "/v1/offering/enrollments/a", keys).statusCode());
                assertEquals(401, send("not-a-token", method, "/v1/offering/enrollments/a", keys).statusCode());
                assertEquals(401, client.send(HttpRequest
                        .newBuilder(URI.create("http://127.0.0.1:" + server.port() + "/v1/offering/enrollments/a"))
                        .method(method, HttpRequest.BodyPublishers.noBody())
                        .header("Idempotency-Key", keys[0])
                        .build(), HttpResponse.BodyHandlers.discarding()).statusCode());
            }
        }
        assertEquals(400, send(learner, "PUT", "/v1/offering/enrollments/b", "has space").statusCode());
        assertEquals(List.of(), service.getSnapshot().enrolledIds());
    }

    @Test
    void anotherSubjectNeverGetsAStoredResponse() throws Exception {
        String a = HttpTestAuth.token("a", "LEARNER");
        String path = "/v1/offering/enrollments/a";
        call(201, a, "PUT", path, "k1");

        // no permission for this learner: refused before any lookup
        call(403, HttpTestAuth.token("b", "LEARNER"), "PUT", path, "k1");
        // permitted, but another subject: its own scope, so the operation runs
        call(409, HttpTestAuth.token("r", "REGISTRAR"), "PUT", path, "k1");
        // the same subject after losing the permission: still refused
        call(403, HttpTestAuth.token("a"), "PUT", path, "k1");
    }

    @Test
    void aStoreThatCannotStoreResponsesFailsAKeyedRequestWithoutRunningIt() throws Exception {
        server.stop();
        CourseOfferingService plain = (CourseOfferingService) Proxy.newProxyInstance(
                getClass().getClassLoader(), new Class<?>[] {CourseOfferingService.class},
                (proxy, method, args) -> method.invoke(service, args));
        server = serve(plain);

        call(500, admin, "PUT", "/v1/offering/enrollments/a", "k1");

        assertEquals(List.of(), service.getSnapshot().enrolledIds());
    }
}
