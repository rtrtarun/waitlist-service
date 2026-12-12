package com.assessment.waitlist.http;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.assessment.waitlist.api.CourseOfferingService;
import com.assessment.waitlist.api.LearnerRegistry;
import com.assessment.waitlist.model.DropStatus;
import com.assessment.waitlist.model.EnrollStatus;
import com.assessment.waitlist.model.OfferingConfig;
import com.assessment.waitlist.service.InMemoryCourseOfferingService;
import com.assessment.waitlist.service.InMemoryLearnerDirectory;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Set;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class WaitlistHttpApiTest {
    private static final String ENROLL = "/v1/offering/enrollments/{learnerId}";
    private WaitlistHttpServer server;
    private HttpClient client;
    private String base;

    @BeforeEach
    void start() throws IOException {
        var directory = new InMemoryLearnerDirectory();
        var service = new InMemoryCourseOfferingService(new OfferingConfig("CS201", 2, Set.of("CS101")), directory);
        server = new WaitlistHttpServer(service, directory, new InetSocketAddress(InetAddress.getLoopbackAddress(), 0));
        server.start();
        client = HttpClient.newHttpClient();
        base = "http://127.0.0.1:" + server.port();
    }

    @AfterEach
    void stop() {
        server.stop();
    }

    private HttpResponse<String> send(String method, String path) throws Exception {
        HttpRequest req = HttpRequest.newBuilder(URI.create(base + path))
                .method(method, HttpRequest.BodyPublishers.noBody()).build();
        return client.send(req, HttpResponse.BodyHandlers.ofString());
    }

    private static String contentType(HttpResponse<String> res) {
        return res.headers().firstValue("Content-Type").orElse(null);
    }

    /** The one choke point: every documented exchange is validated against openapi.yaml. */
    private HttpResponse<String> call(String method, String path) throws Exception {
        HttpResponse<String> res = send(method, path);
        OpenApiContract.assertConforms(method, path, res.statusCode(), contentType(res), res.body());
        return res;
    }

    /** Blank or empty learnerId: invalid by the spec itself, so only the response is validated against the operation. */
    private HttpResponse<String> callInvalidId(String method, String path, String template) throws Exception {
        HttpResponse<String> res = send(method, path);
        OpenApiContract.assertInvalidRequestResponseConforms(method, template, res.statusCode(), contentType(res), res.body());
        return res;
    }

    /** Routing failures the contract does not document (unknown path or method): must be reported as such. */
    private HttpResponse<String> callUndocumented(String expectedKey, String method, String path) throws Exception {
        HttpResponse<String> res = send(method, path);
        OpenApiContract.assertUndocumented(expectedKey, method, path, res.statusCode(), contentType(res), res.body());
        return res;
    }

    private void learner(String id, String courses) throws Exception {
        assertEquals(200, call("PUT", "/v1/learners/" + id + "?completedCourses=" + courses).statusCode());
    }

    @Test
    void enrollWaitlistDuplicateAndPromotionOverHttp() throws Exception {
        for (String id : new String[] {"s1", "s2", "s3", "s4"}) {
            learner(id, "CS101");
        }
        assertEquals(201, call("PUT", "/v1/offering/enrollments/s1").statusCode());
        assertEquals(201, call("PUT", "/v1/offering/enrollments/s2").statusCode());
        HttpResponse<String> waitlisted = call("PUT", "/v1/offering/enrollments/s3");
        assertEquals(202, waitlisted.statusCode());
        assertTrue(waitlisted.body().contains("\"waitlistPosition\":1"));
        assertEquals(202, call("PUT", "/v1/offering/enrollments/s4").statusCode());

        HttpResponse<String> dup = call("PUT", "/v1/offering/enrollments/s3");
        assertEquals(409, dup.statusCode());
        assertTrue(dup.body().contains("ALREADY_WAITLISTED"));
        assertEquals(409, call("PUT", "/v1/offering/enrollments/s1").statusCode());

        HttpResponse<String> drop = call("DELETE", "/v1/offering/enrollments/s1");
        assertEquals(200, drop.statusCode());
        assertTrue(drop.body().contains("\"promotedLearnerId\":\"s3\""));

        HttpResponse<String> snap = call("GET", "/v1/offering");
        assertEquals(200, snap.statusCode());
        assertTrue(snap.body().contains("\"enrolledIds\":[\"s2\",\"s3\"]"));
        assertTrue(snap.body().contains("\"waitlistIds\":[\"s4\"]"));
        assertTrue(snap.body().contains("\"availableSeats\":0"));
    }

    @Test
    void rejectionsAndInvalidRequests() throws Exception {
        learner("weak", "");
        HttpResponse<String> prereq = call("PUT", "/v1/offering/enrollments/weak");
        assertEquals(422, prereq.statusCode());
        assertTrue(prereq.body().contains("\"missingPrerequisites\":[\"CS101\"]"));

        assertEquals(404, call("PUT", "/v1/offering/enrollments/ghost").statusCode());
        assertEquals(400, call("PUT", "/v1/offering/enrollments/%20s1%20").statusCode());
        assertEquals(400, callInvalidId("PUT", "/v1/offering/enrollments/", ENROLL).statusCode());
        assertEquals(400, callInvalidId("DELETE", "/v1/offering/enrollments/%20", ENROLL).statusCode());
        assertEquals(400, call("PUT", "/v1/learners/%20x").statusCode());
    }

    @Test
    void repeatedAndUnknownDropsReturnNotFoundWithoutChangingState() throws Exception {
        learner("s1", "CS101");
        assertEquals(201, call("PUT", "/v1/offering/enrollments/s1").statusCode());
        assertEquals(200, call("DELETE", "/v1/offering/enrollments/s1").statusCode());
        HttpResponse<String> again = call("DELETE", "/v1/offering/enrollments/s1");
        assertEquals(404, again.statusCode());
        assertTrue(again.body().contains("NOT_ENROLLED"));
        assertEquals(404, call("DELETE", "/v1/offering/enrollments/never").statusCode());
        assertTrue(call("GET", "/v1/offering").body().contains("\"availableSeats\":2"));
    }

    @Test
    void routingErrorsAndOps() throws Exception {
        assertEquals(405, callUndocumented("validation.request.operation.notAllowed", "POST", "/v1/offering/enrollments/s1").statusCode());
        assertEquals(405, callUndocumented("validation.request.operation.notAllowed", "DELETE", "/v1/offering").statusCode());
        assertEquals(404, callUndocumented("validation.request.path.missing", "GET", "/v1/nothing").statusCode());
        assertEquals(404, callUndocumented("validation.request.path.missing", "GET", "/other").statusCode());
        assertEquals(200, call("GET", "/v1/health").statusCode());
        HttpResponse<String> spec = call("GET", "/v1/openapi.yaml");
        assertEquals(200, spec.statusCode());
        assertTrue(spec.body().startsWith("openapi: 3.0.3"));
    }

    // ---- Problem Details (security-design 7): media type and body per row of the table ----

    private static final String JSON_TYPE = "application/json; charset=utf-8";
    private static final String PROBLEM_TYPE = "application/problem+json; charset=utf-8";

    private static void assertProblem(HttpResponse<String> res, int status, String title, String code, String detail) {
        assertEquals(PROBLEM_TYPE, contentType(res));
        assertEquals("{\"type\":\"urn:waitlist:problem:" + code.toLowerCase().replace('_', '-')
                + "\",\"title\":\"" + title + "\",\"status\":" + status
                + ",\"detail\":\"" + detail + "\",\"code\":\"" + code + "\"}", res.body());
    }

    @Test
    void mediaTypeTableRowsThatNeedNoAuth() throws Exception {
        HttpResponse<String> enroll400 = call("PUT", "/v1/offering/enrollments/%20s1%20");
        assertEquals(400, enroll400.statusCode());
        assertEquals(JSON_TYPE, contentType(enroll400));
        assertTrue(enroll400.body().contains("\"status\":\"INVALID_REQUEST\""));

        HttpResponse<String> drop400 = call("DELETE", "/v1/offering/enrollments/%20s1%20");
        assertEquals(400, drop400.statusCode());
        assertEquals(JSON_TYPE, contentType(drop400));
        assertTrue(drop400.body().contains("\"status\":\"INVALID_REQUEST\""));

        HttpResponse<String> learner400 = call("PUT", "/v1/learners/%20s1%20");
        assertEquals(400, learner400.statusCode());
        assertEquals(PROBLEM_TYPE, contentType(learner400));
        assertTrue(learner400.body().contains("\"code\":\"BAD_REQUEST\""));
        assertTrue(learner400.body().contains("\"status\":400"));
        assertTrue(learner400.body().contains("\"type\":\"urn:waitlist:problem:bad-request\""));

        HttpResponse<String> drop404 = call("DELETE", "/v1/offering/enrollments/never-seen");
        assertEquals(404, drop404.statusCode());
        assertEquals(JSON_TYPE, contentType(drop404));
        assertTrue(drop404.body().contains("NOT_ENROLLED"));

        HttpResponse<String> unknown = callUndocumented("validation.request.path.missing", "GET", "/v1/nothing");
        assertEquals(404, unknown.statusCode());
        assertProblem(unknown, 404, "Not Found", "NOT_FOUND", "No such resource.");
    }

    @Test
    void notFoundAndMethodNotAllowedAreProblemJson() throws Exception {
        assertProblem(callUndocumented("validation.request.path.missing", "GET", "/other"),
                404, "Not Found", "NOT_FOUND", "No such resource.");

        HttpResponse<String> post = callUndocumented("validation.request.operation.notAllowed", "POST", "/v1/offering/enrollments/s1");
        assertEquals(405, post.statusCode());
        assertEquals("PUT, DELETE", post.headers().firstValue("Allow").orElse(null));
        assertProblem(post, 405, "Method Not Allowed", "METHOD_NOT_ALLOWED", "Allowed: PUT, DELETE");

        HttpResponse<String> del = callUndocumented("validation.request.operation.notAllowed", "DELETE", "/v1/offering");
        assertEquals("GET", del.headers().firstValue("Allow").orElse(null));
        assertProblem(del, 405, "Method Not Allowed", "METHOD_NOT_ALLOWED", "Allowed: GET");
    }

    @Test
    void unexpectedFailureReturnsProblemJson500AndTheServerKeepsServing() throws Exception {
        var failing = new WaitlistHttpServer(throwing(CourseOfferingService.class), throwing(LearnerRegistry.class),
                new InetSocketAddress(InetAddress.getLoopbackAddress(), 0));
        failing.start();
        try {
            String failBase = "http://127.0.0.1:" + failing.port();
            for (String[] r : new String[][] {{"PUT", "/v1/offering/enrollments/s1"}, {"DELETE", "/v1/offering/enrollments/s1"},
                    {"PUT", "/v1/learners/a"}, {"GET", "/v1/offering"}}) {
                HttpResponse<String> res = client.send(HttpRequest.newBuilder(URI.create(failBase + r[1]))
                        .method(r[0], HttpRequest.BodyPublishers.noBody()).build(), HttpResponse.BodyHandlers.ofString());
                assertEquals(500, res.statusCode(), r[0] + " " + r[1]);
                assertProblem(res, 500, "Internal Server Error", "INTERNAL_ERROR", "Unexpected server error.");
                assertFalse(res.body().contains("injected"));
            }
            assertEquals(200, client.send(HttpRequest.newBuilder(URI.create(failBase + "/v1/health")).build(),
                    HttpResponse.BodyHandlers.ofString()).statusCode());
        } finally {
            failing.stop();
        }
    }

    @SuppressWarnings("unchecked")
    static <T> T throwing(Class<T> type) {
        return (T) java.lang.reflect.Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[] {type},
                (proxy, method, args) -> {
                    throw new IllegalStateException("injected failure");
                });
    }

    // ---- Contract tests: published OpenAPI document vs. implementation ----

    @Test
    void openApiDocumentDeclaresEveryRouteStatusAndEnumValue() throws Exception {
        String yaml = Files.readString(Path.of("src/main/resources/openapi/openapi.yaml"), StandardCharsets.UTF_8);
        for (String route : WaitlistHttpServer.supportedRoutes()) {
            String path = route.substring(route.indexOf(' ') + 1);
            assertTrue(yaml.contains("  " + path + ":"), "spec missing path " + path);
        }
        for (EnrollStatus s : EnrollStatus.values()) {
            assertTrue(yaml.contains("        - " + s.name()), "spec missing enroll status " + s);
            assertTrue(yaml.contains("'" + HttpStatusMapper.forEnroll(s) + "'"), "spec missing HTTP code for " + s);
        }
        for (DropStatus s : DropStatus.values()) {
            assertTrue(yaml.contains("        - " + s.name()), "spec missing drop status " + s);
            assertTrue(yaml.contains("'" + HttpStatusMapper.forDrop(s) + "'"), "spec missing HTTP code for " + s);
        }
    }
}
