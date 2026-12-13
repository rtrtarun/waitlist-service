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
        server = new WaitlistHttpServer(HttpTestAuth.verifier(), HttpTestAuth.secured(service, directory),
                new InetSocketAddress(InetAddress.getLoopbackAddress(), 0));
        server.start();
        client = HttpClient.newHttpClient();
        base = "http://127.0.0.1:" + server.port();
    }

    @AfterEach
    void stop() {
        server.stop();
    }

    /** Default caller for the functional tests: an admin (may do everything). */
    private final String adminToken = HttpTestAuth.admin();

    private HttpResponse<String> send(String method, String path) throws Exception {
        return sendAs(adminToken, method, path);
    }

    /** {@code token == null} sends no Authorization header. */
    private HttpResponse<String> sendAs(String token, String method, String path) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(base + path))
                .method(method, HttpRequest.BodyPublishers.noBody());
        if (token != null) {
            b.header("Authorization", "Bearer " + token);
        }
        return client.send(b.build(), HttpResponse.BodyHandlers.ofString());
    }

    private static String contentType(HttpResponse<String> res) {
        return res.headers().firstValue("Content-Type").orElse(null);
    }

    /** The one choke point: every documented exchange is validated against openapi.yaml. */
    private HttpResponse<String> call(String method, String path) throws Exception {
        HttpResponse<String> res = send(method, path);
        OpenApiContract.assertConforms(method, path, res.statusCode(), contentType(res), res.body(), OpenApiContract.headers(res));
        return res;
    }

    /** Blank or empty learnerId: invalid by the spec itself, so only the response is validated against the operation. */
    private HttpResponse<String> callInvalidId(String method, String path, String template) throws Exception {
        HttpResponse<String> res = send(method, path);
        OpenApiContract.assertInvalidRequestResponseConforms(method, template, res.statusCode(), contentType(res), res.body(), OpenApiContract.headers(res));
        return res;
    }

    /** Routing failures the contract does not document (unknown path or method): must be reported as such. */
    private HttpResponse<String> callUndocumented(String expectedKey, String method, String path) throws Exception {
        HttpResponse<String> res = send(method, path);
        OpenApiContract.assertUndocumented(expectedKey, method, path, res.statusCode(), contentType(res), res.body(), OpenApiContract.headers(res));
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
    void mediaTypeTableRowsForAdmin() throws Exception {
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
        var failing = new WaitlistHttpServer(HttpTestAuth.verifier(),
                HttpTestAuth.secured(throwing(CourseOfferingService.class), throwing(LearnerRegistry.class)),
                new InetSocketAddress(InetAddress.getLoopbackAddress(), 0));
        failing.start();
        try {
            String failBase = "http://127.0.0.1:" + failing.port();
            for (String[] r : new String[][] {{"PUT", "/v1/offering/enrollments/s1"}, {"DELETE", "/v1/offering/enrollments/s1"},
                    {"PUT", "/v1/learners/a"}, {"GET", "/v1/offering"}}) {
                HttpResponse<String> res = client.send(HttpRequest.newBuilder(URI.create(failBase + r[1]))
                        .header("Authorization", "Bearer " + adminToken)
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

    // ---- Authentication and authorization (security-design 4.1, 5.5, 7, 10) ----

    private static final String UNAUTH = "Bearer realm=\"waitlist\"";
    private static final String INVALID = "Bearer realm=\"waitlist\", error=\"invalid_token\"";

    private final String learnerA = HttpTestAuth.token("a", "LEARNER");
    private final String registrar = HttpTestAuth.token("reg", "REGISTRAR");

    private void assert401(HttpResponse<String> res, String wwwAuthenticate) {
        assertEquals(401, res.statusCode());
        assertEquals(wwwAuthenticate, res.headers().firstValue("WWW-Authenticate").orElse(null));
        assertProblem(res, 401, "Unauthorized", "UNAUTHORIZED", "Missing or invalid bearer token.");
    }

    private void assert403(HttpResponse<String> res) {
        assertEquals(403, res.statusCode());
        assertProblem(res, 403, "Forbidden", "FORBIDDEN", "You are not allowed to perform this operation.");
    }

    /** Response-only contract check against a named operation (for ids the request validator cannot match). */
    private HttpResponse<String> asTemplate(String token, String method, String path, String template) throws Exception {
        HttpResponse<String> res = sendAs(token, method, path);
        OpenApiContract.assertInvalidRequestResponseConforms(method, template, res.statusCode(), contentType(res), res.body(), OpenApiContract.headers(res));
        return res;
    }

    private HttpResponse<String> conforming(String token, String method, String path) throws Exception {
        HttpResponse<String> res = sendAs(token, method, path);
        OpenApiContract.assertConforms(method, path, res.statusCode(), contentType(res), res.body(), OpenApiContract.headers(res));
        return res;
    }

    @Test
    void protectedRoutesWithoutTokenAre401WithChallenge() throws Exception {
        for (String[] r : new String[][] {{"GET", "/v1/offering"}, {"PUT", "/v1/offering/enrollments/s1"},
                {"DELETE", "/v1/offering/enrollments/s1"}, {"PUT", "/v1/learners/a"}}) {
            assert401(conforming(null, r[0], r[1]), UNAUTH);
        }
    }

    @Test
    void invalidTokensAre401WithInvalidTokenChallengeAndNoReasonLeaks() throws Exception {
        String expired = HttpTestAuth.sign(new com.nimbusds.jwt.JWTClaimsSet.Builder().issuer(HttpTestAuth.ISS)
                .audience(HttpTestAuth.AUD).subject("a").issueTime(new java.util.Date(0))
                .expirationTime(new java.util.Date(1000)).claim("roles", java.util.List.of("ADMIN")).build(),
                HttpTestAuth.SECRET);
        String wrongKey = HttpTestAuth.sign(new com.nimbusds.jwt.JWTClaimsSet.Builder().issuer(HttpTestAuth.ISS)
                .audience(HttpTestAuth.AUD).subject("a").issueTime(new java.util.Date())
                .expirationTime(new java.util.Date(System.currentTimeMillis() + 60_000)).claim("roles", java.util.List.of("ADMIN")).build(),
                "a-different-secret-that-is-long-enough-for-hs256");
        for (String bad : new String[] {"garbage", "a.b.c", expired, wrongKey, adminToken + "x"}) {
            HttpResponse<String> res = conforming(bad, "GET", "/v1/offering");
            assert401(res, INVALID);
        }
    }

    @Test
    void schemeAndHeaderShapeRules() throws Exception {
        // Wrong scheme or no credentials: plain challenge. Two spaces before the token: a presented but invalid credential.
        assert401(sendWithAuthorization("Basic dXNlcjpwYXNz"), UNAUTH);
        assert401(sendWithAuthorization("Bearer"), UNAUTH);
        assert401(sendWithAuthorization("Bearer "), UNAUTH); // the server trims the trailing space: same as "Bearer"
        assert401(sendWithAuthorization("Bearer  " + adminToken), INVALID); // two spaces: not a single space
        assert401(sendWithAuthorization(adminToken), UNAUTH);
        // The scheme is case-insensitive.
        assertEquals(200, sendWithAuthorization("bearer " + adminToken).statusCode());
        assertEquals(200, sendWithAuthorization("BEARER " + adminToken).statusCode());
    }

    private HttpResponse<String> sendWithAuthorization(String value) throws Exception {
        return client.send(HttpRequest.newBuilder(URI.create(base + "/v1/offering")).header("Authorization", value).build(),
                HttpResponse.BodyHandlers.ofString());
    }

    @Test
    void twoAuthorizationHeadersAre401EvenWhenOneIsValid() throws Exception {
        HttpResponse<String> res = client.send(HttpRequest.newBuilder(URI.create(base + "/v1/offering"))
                .header("Authorization", "Bearer " + adminToken).header("Authorization", "Bearer " + adminToken).build(),
                HttpResponse.BodyHandlers.ofString());
        assert401(res, INVALID);
    }

    @Test
    void validlySignedAdminTokenOver16KbIs401AndJustUnderIsAccepted() throws Exception {
        assert401(sendWithAuthorization("Bearer " + paddedAdminToken(16 * 1024 + 200)), INVALID);
        assertEquals(200, sendWithAuthorization("Bearer " + paddedAdminToken(16 * 1024 - 200)).statusCode());
    }

    /** A validly signed admin token (a "pad" claim fills it) whose serialized length is close to {@code target}. */
    private static String paddedAdminToken(int target) {
        java.time.Instant now = java.time.Instant.now();
        int pad = 0;
        String token = "";
        for (int i = 0; i < 4; i++) { // base64 inflates the claim by 4/3: converge on the target length
            token = HttpTestAuth.sign(new com.nimbusds.jwt.JWTClaimsSet.Builder().issuer(HttpTestAuth.ISS)
                    .audience(HttpTestAuth.AUD).subject("admin-1").issueTime(java.util.Date.from(now))
                    .expirationTime(java.util.Date.from(now.plusSeconds(300))).claim("roles", java.util.List.of("ADMIN"))
                    .claim("pad", "p".repeat(pad)).build(), HttpTestAuth.SECRET);
            pad = Math.max(0, pad + (target - token.length()) * 3 / 4);
        }
        assertTrue(Math.abs(token.length() - target) < 100, "padding did not converge: " + token.length());
        return token;
    }

    @Test
    void rejectedTokenIsLoggedOnceWithTheReasonAndNeverTheToken() throws Exception {
        java.util.logging.Logger jul = java.util.logging.Logger.getLogger(WaitlistHttpServer.class.getName());
        java.util.List<String> lines = new java.util.concurrent.CopyOnWriteArrayList<>();
        java.util.logging.Handler capture = new java.util.logging.Handler() {
            @Override public void publish(java.util.logging.LogRecord r) {
                lines.add(new java.util.logging.SimpleFormatter().formatMessage(r));
            }
            @Override public void flush() { }
            @Override public void close() { }
        };
        java.util.logging.Level previous = jul.getLevel();
        jul.setLevel(java.util.logging.Level.ALL);
        jul.addHandler(capture);
        String bad = adminToken + "x";
        try {
            assert401(sendWithAuthorization("Bearer " + bad), INVALID);
        } finally {
            jul.removeHandler(capture);
            jul.setLevel(previous);
        }
        // H2-05: the access line ("access", written by this class too) is not a rejection line; it is tested in RequestIdAccessLogHttpTest.
        lines.removeIf("access"::equals);
        assertEquals(1, lines.size(), lines.toString());
        assertTrue(lines.get(0).startsWith("token rejected: ") && lines.get(0).length() > "token rejected: ".length(), lines.get(0));
        assertFalse(lines.get(0).contains(bad) || lines.get(0).contains(adminToken));
    }

    @Test
    void publicEndpointsNeedNoTokenAndIgnoreABadOne() throws Exception {
        assertEquals(200, conforming(null, "GET", "/v1/health").statusCode());
        assertEquals(200, conforming(null, "GET", "/v1/openapi.yaml").statusCode());
        assertEquals(200, conforming(null, "GET", "/v1/health/ready").statusCode());
        assertEquals(200, conforming("not-a-token", "GET", "/v1/health/ready").statusCode());
        assertEquals(200, conforming("not-a-token", "GET", "/v1/health").statusCode());
        assertEquals(200, conforming("not-a-token", "GET", "/v1/openapi.yaml").statusCode());
        HttpResponse<String> health = conforming(null, "GET", "/v1/health");
        assertEquals("{\"status\":\"UP\"}", health.body());
    }

    @Test
    void otherMethodsOnPublicPathsAreProtected() throws Exception {
        for (String path : new String[] {"/v1/health", "/v1/health/ready", "/v1/openapi.yaml"}) {
            HttpResponse<String> none = sendAs(null, "POST", path);
            OpenApiContract.assertUndocumented("validation.request.operation.notAllowed", "POST", path,
                    none.statusCode(), contentType(none), none.body(), OpenApiContract.headers(none));
            assert401(none, UNAUTH);
            for (String token : new String[] {learnerA, adminToken}) {
                HttpResponse<String> res = sendAs(token, "POST", path);
                OpenApiContract.assertUndocumented("validation.request.operation.notAllowed", "POST", path,
                        res.statusCode(), contentType(res), res.body(), OpenApiContract.headers(res));
                assertEquals(405, res.statusCode());
                assertEquals("GET", res.headers().firstValue("Allow").orElse(null));
                assertProblem(res, 405, "Method Not Allowed", "METHOD_NOT_ALLOWED", "Allowed: GET");
            }
        }
    }

    @Test
    void unknownPathsAre404WithoutAToken() throws Exception {
        HttpResponse<String> res = sendAs(null, "GET", "/v1/nothing");
        assertEquals(404, res.statusCode());
        assertProblem(res, 404, "Not Found", "NOT_FOUND", "No such resource.");
        assertEquals(404, sendAs("garbage", "PUT", "/v1/offering/enrollments/a/b").statusCode());
    }

    @Test
    void learnerOwnIdAndStaffRights() throws Exception {
        learner("a", "CS101");
        learner("b", "CS101");
        assertEquals(201, conforming(learnerA, "PUT", "/v1/offering/enrollments/a").statusCode());
        assertEquals(200, conforming(learnerA, "DELETE", "/v1/offering/enrollments/a").statusCode());
        assert403(conforming(learnerA, "PUT", "/v1/offering/enrollments/b"));
        assert403(conforming(learnerA, "DELETE", "/v1/offering/enrollments/b"));
        assert403(conforming(learnerA, "GET", "/v1/offering"));
        assert403(conforming(learnerA, "PUT", "/v1/learners/a"));
        assert403(conforming(registrar, "PUT", "/v1/learners/a"));
        assertEquals(200, conforming(registrar, "GET", "/v1/offering").statusCode());
        assertEquals(201, conforming(registrar, "PUT", "/v1/offering/enrollments/b").statusCode());
        assertEquals(200, conforming(registrar, "DELETE", "/v1/offering/enrollments/b").statusCode());
        assertEquals(200, conforming(adminToken, "PUT", "/v1/learners/c?completedCourses=CS101").statusCode());
    }

    @Test
    void authenticatedCallerWithNoRecognisedRoleIsDeniedEverything() throws Exception {
        String none = HttpTestAuth.token("a");
        String unknownOnly = HttpTestAuth.token("a", "SUPERUSER", "teacher");
        for (String token : new String[] {none, unknownOnly}) {
            assert403(conforming(token, "GET", "/v1/offering"));
            assert403(conforming(token, "PUT", "/v1/offering/enrollments/a"));
            assert403(conforming(token, "DELETE", "/v1/offering/enrollments/a"));
            assert403(conforming(token, "PUT", "/v1/learners/a"));
        }
    }

    @Test
    void identityIsOnlyTheTokenSubject() throws Exception {
        learner("a", "CS101");
        learner("b", "CS101");
        // Query parameters and headers claiming to be "b" or "admin" change nothing.
        HttpResponse<String> viaQuery = conforming(learnerA, "PUT", "/v1/offering/enrollments/b?learnerId=a&sub=b&role=ADMIN");
        assert403(viaQuery);
        HttpResponse<String> viaHeaders = client.send(HttpRequest.newBuilder(URI.create(base + "/v1/offering/enrollments/b"))
                .header("Authorization", "Bearer " + learnerA).header("X-Learner-Id", "b").header("X-Role", "ADMIN")
                .PUT(HttpRequest.BodyPublishers.ofString("{\"learnerId\":\"b\",\"roles\":[\"ADMIN\"]}")).build(),
                HttpResponse.BodyHandlers.ofString());
        assert403(viaHeaders);
        assertTrue(call("GET", "/v1/offering").body().contains("\"enrolledIds\":[]")); // state unchanged
    }

    @Test
    void learnerGets403BeforeAnyValidationOfTheQueryOrTheId() throws Exception {
        for (String path : new String[] {"/v1/learners/a?completedCourses=%0Abad,%FF", "/v1/learners/a?completedCourses=%20",
                "/v1/learners/a?completedCourses=%20x%20", "/v1/learners/%0A?completedCourses=CS101"}) {
            HttpResponse<String> res = sendAs(learnerA, "PUT", path);
            assert403(res);
            assertFalse(res.body().contains("bad"));
        }
    }

    @Test
    void denialsChangeNothing() throws Exception {
        learner("a", "CS101");
        learner("b", "CS101");
        assertEquals(201, call("PUT", "/v1/offering/enrollments/b").statusCode());
        String before = call("GET", "/v1/offering").body();
        assert403(conforming(learnerA, "DELETE", "/v1/offering/enrollments/b"));
        assert403(conforming(learnerA, "PUT", "/v1/learners/a?completedCourses=X"));
        assertEquals(before, call("GET", "/v1/offering").body());
        assertEquals("{\"learnerId\":\"a\",\"completedCourses\":[\"CS101\"]}", call("PUT", "/v1/learners/a?completedCourses=CS101").body());
    }

    // ---- Ordering (security-design 5.5) ----

    @Test
    void orderingAuthenticationBeforeMethodAndPolicyBeforeValidation() throws Exception {
        // POST to a protected path: 401 without a token, 405 with one.
        HttpResponse<String> noToken = sendAs(null, "POST", "/v1/offering/enrollments/s1");
        OpenApiContract.assertUndocumented("validation.request.operation.notAllowed", "POST", "/v1/offering/enrollments/s1",
                noToken.statusCode(), contentType(noToken), noToken.body(), OpenApiContract.headers(noToken));
        assert401(noToken, UNAUTH);
        HttpResponse<String> withToken = sendAs(learnerA, "POST", "/v1/offering/enrollments/s1");
        assertEquals(405, withToken.statusCode());
        assertEquals("PUT, DELETE", withToken.headers().firstValue("Allow").orElse(null));
        // A learner gets 403 for a blank-ish id (not their own id); an admin gets the domain 400.
        assert403(conforming(learnerA, "PUT", "/v1/offering/enrollments/%20s1%20"));
        HttpResponse<String> admin = conforming(adminToken, "PUT", "/v1/offering/enrollments/%20s1%20");
        assertEquals(400, admin.statusCode());
        assertEquals(JSON_TYPE, contentType(admin));
        assertTrue(admin.body().contains("\"status\":\"INVALID_REQUEST\""));
        // 403 beats domain 404: a learner may not probe other ids.
        assert403(conforming(learnerA, "PUT", "/v1/offering/enrollments/ghost"));
    }

    // ---- Path-segment edge cases (security-design 5.5 table) ----

    private void edgeRow(String segment, int adminStatus, String adminBodyPart, String adminType) throws Exception {
        String path = "/v1/offering/enrollments/" + segment;
        for (String method : new String[] {"PUT", "DELETE"}) {
            assert401(asTemplate(null, method, path, ENROLL), UNAUTH);
            assert403(asTemplate(learnerA, method, path, ENROLL));
            HttpResponse<String> admin = asTemplate(adminToken, method, path, ENROLL);
            assertEquals(adminStatus, admin.statusCode(), method + " " + path);
            assertEquals(adminType, contentType(admin));
            assertTrue(admin.body().contains(adminBodyPart), admin.body());
        }
    }

    @Test
    void edgeEmptySegment() throws Exception {
        edgeRow("", 400, "\"status\":\"INVALID_REQUEST\"", JSON_TYPE);
    }

    @Test
    void edgeLeadingOrTrailingSpace() throws Exception {
        edgeRow("%20a", 400, "\"status\":\"INVALID_REQUEST\"", JSON_TYPE);
        edgeRow("a%20", 400, "\"status\":\"INVALID_REQUEST\"", JSON_TYPE);
    }

    @Test
    void edgeEncodedSlashPlusInvalidUtf8AndNewline() throws Exception {
        edgeRow("a%2Fb", 404, "\"learnerId\":\"a/b\"", JSON_TYPE);
        edgeRow("a+b", 404, "\"learnerId\":\"a+b\"", JSON_TYPE);
        edgeRow("%FF", 404, "\"learnerId\":\"�\"", JSON_TYPE);
        edgeRow("a%0Ab", 404, "\"learnerId\":\"a\\nb\"", JSON_TYPE);
    }

    @Test
    void edgeOwnIdIsAllowedForTheLearnerAndAdmin() throws Exception {
        learner("a", "CS101");
        assert401(conforming(null, "PUT", "/v1/offering/enrollments/a"), UNAUTH);
        assertEquals(201, conforming(learnerA, "PUT", "/v1/offering/enrollments/a").statusCode());
        assertEquals(200, conforming(adminToken, "DELETE", "/v1/offering/enrollments/a").statusCode());
    }

    @Test
    void edgeMalformedEscapeIsAnHtml400FromTheJdkServerForEveryCaller() throws Exception {
        for (String token : new String[] {null, learnerA, adminToken}) {
            String raw = rawRequest("GET /v1/offering/enrollments/%zz HTTP/1.1", token);
            assertTrue(raw.startsWith("HTTP/1.1 400"), raw);
            assertTrue(raw.toLowerCase().contains("content-type: text/html"), raw);
        }
    }

    private String rawRequest(String requestLine, String token) throws Exception {
        try (java.net.Socket socket = new java.net.Socket(InetAddress.getLoopbackAddress(), server.port())) {
            String auth = token == null ? "" : "Authorization: Bearer " + token + "\r\n";
            socket.getOutputStream().write((requestLine + "\r\nHost: localhost\r\n" + auth + "Connection: close\r\n\r\n")
                    .getBytes(StandardCharsets.US_ASCII));
            socket.getOutputStream().flush();
            return new String(socket.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    @Test
    void deniedNewlineTargetProducesOneLogLine() throws Exception {
        java.util.logging.Logger jul = java.util.logging.Logger.getLogger(
                com.assessment.waitlist.security.SecuredWaitlistService.class.getName());
        java.util.List<String> lines = new java.util.concurrent.CopyOnWriteArrayList<>();
        java.util.logging.Handler capture = new java.util.logging.Handler() {
            @Override public void publish(java.util.logging.LogRecord r) {
                lines.add(new java.util.logging.SimpleFormatter().formatMessage(r));
            }
            @Override public void flush() { }
            @Override public void close() { }
        };
        java.util.logging.Level previous = jul.getLevel();
        jul.setLevel(java.util.logging.Level.ALL);
        jul.addHandler(capture);
        try {
            assert403(asTemplate(learnerA, "PUT", "/v1/offering/enrollments/a%0Ab", ENROLL));
        } finally {
            jul.removeHandler(capture);
            jul.setLevel(previous);
        }
        assertEquals(1, lines.size(), lines.toString());
        assertTrue(lines.get(0).contains("a\\nb"), lines.get(0));
        assertFalse(lines.get(0).contains("\n") || lines.get(0).contains("\r"));
        assertFalse(lines.get(0).contains(learnerA), "the token must never be logged");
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

    // ---- Contract: security declarations, roles, 401 and 403 (security-design 9) ----

    private static final Set<String> PUBLIC_OPERATIONS = Set.of("GET /v1/health", "GET /v1/health/ready", "GET /v1/openapi.yaml");

    private static java.util.Map<String, io.swagger.v3.oas.models.Operation> specOperations() {
        var api = OpenApiContract.parse(OpenApiContract.specText()).getOpenAPI();
        var ops = new java.util.TreeMap<String, io.swagger.v3.oas.models.Operation>();
        api.getPaths().forEach((path, item) -> item.readOperationsMap()
                .forEach((method, op) -> ops.put(method + " " + path, op)));
        return ops;
    }

    @Test
    void specOperationsAreExactlyTheServedRoutes() {
        assertEquals(new java.util.TreeSet<>(WaitlistHttpServer.supportedRoutes()), specOperations().keySet());
    }

    @Test
    void specDeclaresBearerSchemeTopLevelSecurityAndPublicOverrides() {
        var api = OpenApiContract.parse(OpenApiContract.specText()).getOpenAPI();
        var scheme = api.getComponents().getSecuritySchemes().get("bearerAuth");
        assertEquals(io.swagger.v3.oas.models.security.SecurityScheme.Type.HTTP, scheme.getType());
        assertEquals("bearer", scheme.getScheme());
        assertEquals("JWT", scheme.getBearerFormat());
        assertEquals(1, api.getSecurity().size());
        assertEquals(Set.of("bearerAuth"), api.getSecurity().get(0).keySet());
        assertEquals(java.util.List.of(), api.getSecurity().get(0).get("bearerAuth"));
        specOperations().forEach((key, op) -> {
            if (PUBLIC_OPERATIONS.contains(key)) {
                assertEquals(java.util.List.of(), op.getSecurity(), key + " must declare security: []");
            } else {
                assertEquals(null, op.getSecurity(), key + " must inherit the top-level bearerAuth requirement");
            }
        });
    }

    @Test
    void roleSchemaListsEveryRoleAndNothingElse() {
        var api = OpenApiContract.parse(OpenApiContract.specText()).getOpenAPI();
        var values = new java.util.TreeSet<String>();
        api.getComponents().getSchemas().get("Role").getEnum().forEach(v -> values.add(String.valueOf(v)));
        var expected = new java.util.TreeSet<String>();
        for (var role : com.assessment.waitlist.security.Role.values()) {
            expected.add(role.name());
        }
        assertEquals(expected, values);
    }

    /** The roles AccessPolicy lets call each protected operation, derived from the code and not retyped. */
    private static Set<com.assessment.waitlist.security.Role> allowedRoles(String operation) {
        var allowed = java.util.EnumSet.noneOf(com.assessment.waitlist.security.Role.class);
        for (var role : com.assessment.waitlist.security.Role.values()) {
            var p = new com.assessment.waitlist.security.Principal("me", Set.of(role));
            boolean ok = switch (operation) {
                case "GET /v1/offering" -> com.assessment.waitlist.security.AccessPolicy.canViewOffering(p);
                case "PUT /v1/offering/enrollments/{learnerId}", "DELETE /v1/offering/enrollments/{learnerId}" ->
                        com.assessment.waitlist.security.AccessPolicy.canActOnEnrollment(p, "me");
                case "PUT /v1/learners/{learnerId}" -> com.assessment.waitlist.security.AccessPolicy.canManageLearners(p);
                default -> throw new AssertionError("no access rule known for " + operation);
            };
            if (ok) {
                allowed.add(role);
            }
        }
        return allowed;
    }

    @Test
    void everyProtectedOperationDeclares401And403AndARolesLineMatchingTheMatrix() {
        for (var e : specOperations().entrySet()) {
            String key = e.getKey();
            var op = e.getValue();
            if (PUBLIC_OPERATIONS.contains(key)) {
                assertFalse(op.getResponses().containsKey("401") || op.getResponses().containsKey("403"),
                        key + " is public and must not document 401 or 403");
                assertTrue(op.getDescription().startsWith("Public"), key);
                continue;
            }
            assertEquals("#/components/responses/Unauthorized", op.getResponses().get("401").get$ref(), key + " 401");
            assertEquals("#/components/responses/Forbidden", op.getResponses().get("403").get$ref(), key + " 403");
            String line = java.util.Arrays.stream(op.getDescription().split("\\R"))
                    .filter(l -> l.startsWith("Roles: ")).findFirst().orElseThrow(() -> new AssertionError(key + " has no Roles line"));
            // The Roles line lists the roles that may call the operation; a later sentence names those that get 403.
            String allowedPart = line.substring("Roles: ".length()).split("\\.\\s|\\.$", 2)[0];
            var listed = java.util.EnumSet.noneOf(com.assessment.waitlist.security.Role.class);
            for (var role : com.assessment.waitlist.security.Role.values()) {
                if (allowedPart.matches(".*\\b" + role.name() + "\\b.*")) {
                    listed.add(role);
                }
            }
            assertEquals(allowedRoles(key), listed, key + " Roles line must match AccessPolicy (security-design 5.4)");
        }
    }

    @Test
    void learnerOwnIdOnlyIsDocumentedOnEnrollAndDrop() {
        var ops = specOperations();
        for (String key : new String[] {"PUT /v1/offering/enrollments/{learnerId}", "DELETE /v1/offering/enrollments/{learnerId}"}) {
            assertTrue(ops.get(key).getDescription().contains("LEARNER (own learnerId only; any other id is 403)"), key);
            var learner = new com.assessment.waitlist.security.Principal("me", Set.of(com.assessment.waitlist.security.Role.LEARNER));
            assertFalse(com.assessment.waitlist.security.AccessPolicy.canActOnEnrollment(learner, "someone-else"));
        }
    }

    @Test
    void infoDescriptionCarriesTheBreakingChangeNote() {
        var api = OpenApiContract.parse(OpenApiContract.specText()).getOpenAPI();
        String d = api.getInfo().getDescription();
        assertTrue(d.contains("Breaking change") && d.contains("401"), d);
        assertTrue(d.contains("plain-HTML 400"), "the server-level 400 note must stay");
    }

    @Test
    void contractValidatorStillChecksUnauthenticatedExchangesWithSecurityDeclared() {
        // No Authorization header is modelled on the validated request, yet the validator must not report the
        // missing credential as a violation (the server's 401 is a documented response, not a request defect).
        assertFalse(OpenApiContract.validate("GET", "/v1/offering", 401, "application/problem+json",
                "{\"type\":\"urn:waitlist:problem:unauthorized\",\"title\":\"Unauthorized\",\"status\":401,"
                        + "\"detail\":\"Missing or invalid bearer token.\",\"code\":\"UNAUTHORIZED\"}", OpenApiContract.WITH_REQUEST_ID).hasErrors());
        // ...and it still rejects a 401 with the wrong media type or a body that breaks the Problem schema.
        assertTrue(OpenApiContract.validate("GET", "/v1/offering", 401, "application/json",
                "{\"type\":\"urn:waitlist:problem:unauthorized\"}", OpenApiContract.WITH_REQUEST_ID).hasErrors());
        assertTrue(OpenApiContract.validate("GET", "/v1/offering", 403, "application/problem+json",
                "{\"status\":\"forbidden\"}", OpenApiContract.WITH_REQUEST_ID).hasErrors());
        // 401 and 403 are not documented on the public routes.
        assertTrue(OpenApiContract.validate("GET", "/v1/health", 401, "application/problem+json",
                "{\"type\":\"t\",\"title\":\"t\",\"status\":401,\"detail\":\"d\",\"code\":\"UNAUTHORIZED\"}", OpenApiContract.WITH_REQUEST_ID).hasErrors());
    }
}
