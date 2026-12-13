package com.assessment.waitlist.http;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.assessment.waitlist.api.CourseOfferingService;
import com.assessment.waitlist.api.LearnerRegistry;
import com.assessment.waitlist.logging.JsonLogFormatter;
import com.assessment.waitlist.logging.RequestIds;
import com.assessment.waitlist.model.OfferingConfig;
import com.assessment.waitlist.security.LogSanitizer;
import com.assessment.waitlist.security.SecuredWaitlistService;
import com.assessment.waitlist.service.InMemoryCourseOfferingService;
import com.assessment.waitlist.service.InMemoryLearnerDirectory;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.swagger.v3.oas.models.OpenAPI;
import io.swagger.v3.oas.models.Operation;
import io.swagger.v3.oas.models.PathItem;
import io.swagger.v3.oas.models.responses.ApiResponse;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * H2-05: request ids and the access line, over a real server. The log capture formats every record with the
 * production {@link JsonLogFormatter} on the logging thread, exactly as the installed handler does.
 */
class RequestIdAccessLogHttpTest {
    private static final ObjectMapper JSON = new ObjectMapper().enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
    private static final String SECURED_LOGGER = SecuredWaitlistService.class.getName();

    private WaitlistHttpServer server;
    private HttpClient client;
    private String base;
    private final String admin = HttpTestAuth.admin();

    private final Logger root = Logger.getLogger("");
    private final List<String> captured = new CopyOnWriteArrayList<>();
    private final Handler capture = new Handler() {
        private final JsonLogFormatter formatter = new JsonLogFormatter();

        @Override
        public void publish(LogRecord record) {
            captured.add(formatter.format(record));
        }

        @Override
        public void flush() {
        }

        @Override
        public void close() {
        }
    };
    private final List<Logger> raised = new ArrayList<>();
    private final List<Level> previousLevels = new ArrayList<>();

    @BeforeEach
    void start() throws Exception {
        capture.setLevel(Level.ALL);
        root.addHandler(capture);
        for (String name : List.of(WaitlistHttpServer.class.getName(), SECURED_LOGGER)) {
            Logger l = Logger.getLogger(name);
            raised.add(l); // strong reference: the level must survive until teardown
            previousLevels.add(l.getLevel());
            l.setLevel(Level.ALL);
        }
        var directory = new InMemoryLearnerDirectory();
        var service = new InMemoryCourseOfferingService(new OfferingConfig("CS201", 2, java.util.Set.of("CS101")), directory);
        server = new WaitlistHttpServer(HttpTestAuth.verifier(), HttpTestAuth.secured(service, directory),
                new InetSocketAddress(InetAddress.getLoopbackAddress(), 0));
        server.start();
        client = HttpClient.newHttpClient();
        base = "http://127.0.0.1:" + server.port();
    }

    @AfterEach
    void stop() {
        server.stop();
        root.removeHandler(capture);
        for (int i = 0; i < raised.size(); i++) {
            raised.get(i).setLevel(previousLevels.get(i));
        }
    }

    private HttpResponse<String> send(String token, String method, String path, String... headers) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(base + path))
                .method(method, HttpRequest.BodyPublishers.noBody());
        if (token != null) {
            b.header("Authorization", "Bearer " + token);
        }
        if ((headers.length & 1) != 0) {
            throw new IllegalArgumentException("headers must be provided as key/value pairs");
        }
        for (int i = 0; i < headers.length; i += 2) {
            b.header(headers[i], headers[i + 1]);
        }
        return client.send(b.build(), HttpResponse.BodyHandlers.ofString());
    }

    private static String id(HttpResponse<String> res) {
        List<String> values = res.headers().allValues(RequestIds.HEADER);
        assertEquals(1, values.size(), "exactly one X-Request-Id on the response: " + values);
        return values.get(0);
    }

    private static boolean isUuid(String s) {
        try {
            return UUID.fromString(s).toString().equals(s);
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    /** Every captured line parsed as JSON, each on exactly one line. */
    private List<JsonNode> lines() throws Exception {
        List<JsonNode> nodes = new ArrayList<>();
        for (String formatted : captured) {
            assertTrue(formatted.endsWith("}\n"), formatted);
            String line = formatted.substring(0, formatted.length() - 1);
            assertFalse(line.contains("\n") || line.contains("\r") || line.contains("\u2028"), line);
            nodes.add(JSON.readTree(line));
        }
        return nodes;
    }

    /**
     * The access lines of the given requests, in order. The server writes the line just after the response, so the
     * client can be back first: wait (bounded) until every id has one, then a moment longer to catch a duplicate.
     */
    private List<JsonNode> accessLinesFor(List<String> requestIds) throws Exception {
        long deadline = System.nanoTime() + 5_000_000_000L;
        while (System.nanoTime() < deadline) {
            List<String> seen = accessLines().stream().map(n -> n.get("requestId").asText()).toList();
            if (seen.containsAll(requestIds)) {
                break;
            }
            Thread.sleep(10);
        }
        Thread.sleep(100);
        List<JsonNode> mine = new ArrayList<>();
        for (String id : requestIds) {
            List<JsonNode> forId = accessLines().stream().filter(n -> n.get("requestId").asText().equals(id)).toList();
            assertEquals(1, forId.size(), "access lines for " + id + ": " + captured);
            mine.add(forId.get(0));
        }
        return mine;
    }

    private List<JsonNode> accessLines() throws Exception {
        return lines().stream().filter(n -> n.get("message").asText().equals("access")).toList();
    }

    private static List<String> ids(List<HttpResponse<String>> responses) {
        return responses.stream().map(RequestIdAccessLogHttpTest::id).toList();
    }

    // ---- The id is echoed on every status ----

    @Test
    void everyStatusEchoesAGeneratedIdWhenNoneIsSent() throws Exception {
        record Case(int status, HttpResponse<String> res) { }
        var directory = new InMemoryLearnerDirectory();
        var failing = new WaitlistHttpServer(HttpTestAuth.verifier(),
                HttpTestAuth.secured(WaitlistHttpApiTest.throwing(CourseOfferingService.class),
                        WaitlistHttpApiTest.throwing(LearnerRegistry.class)),
                () -> false, new InetSocketAddress(InetAddress.getLoopbackAddress(), 0));
        failing.start();
        try {
            String failBase = "http://127.0.0.1:" + failing.port();
            send(admin, "PUT", "/v1/learners/s1?completedCourses=CS101");
            List<Case> cases = new ArrayList<>();
            cases.add(new Case(200, send(null, "GET", "/v1/health")));
            cases.add(new Case(200, send(null, "GET", "/v1/openapi.yaml")));
            cases.add(new Case(200, send(admin, "GET", "/v1/offering")));
            cases.add(new Case(201, send(admin, "PUT", "/v1/offering/enrollments/s1")));
            cases.add(new Case(400, send(admin, "PUT", "/v1/offering/enrollments/%20")));
            cases.add(new Case(400, send(admin, "PUT", "/v1/learners/%20")));
            cases.add(new Case(401, send(null, "GET", "/v1/offering")));
            cases.add(new Case(401, send(admin + "x", "GET", "/v1/offering")));
            cases.add(new Case(403, send(HttpTestAuth.token("a", "LEARNER"), "GET", "/v1/offering")));
            cases.add(new Case(404, send(admin, "GET", "/v1/nope")));
            cases.add(new Case(404, send(admin, "DELETE", "/v1/offering/enrollments/never")));
            cases.add(new Case(405, send(admin, "POST", "/v1/offering")));
            cases.add(new Case(405, send(admin, "POST", "/v1/health")));
            for (String path : List.of("/v1/offering", "/v1/health")) {
                HttpResponse<String> fail = client.send(HttpRequest.newBuilder(URI.create(failBase + path))
                        .header("Authorization", "Bearer " + admin).build(), HttpResponse.BodyHandlers.ofString());
                cases.add(new Case(path.endsWith("offering") ? 500 : 200, fail));
            }
            cases.add(new Case(503, client.send(HttpRequest.newBuilder(URI.create(failBase + "/v1/health/ready")).build(),
                    HttpResponse.BodyHandlers.ofString())));
            List<String> ids = new ArrayList<>();
            for (Case c : cases) {
                assertEquals(c.status, c.res.statusCode(), c.res.uri() + " " + c.res.body());
                String id = id(c.res);
                assertTrue(isUuid(id), "generated id expected, got " + id);
                ids.add(id);
            }
            assertEquals(ids.size(), ids.stream().distinct().count(), "a fresh id per request");
        } finally {
            failing.stop();
        }
    }

    @Test
    void aSafeInboundIdIsEchoedOnEveryStatus() throws Exception {
        String rid = "client-req_1.A";
        send(admin, "PUT", "/v1/learners/s1?completedCourses=CS101", RequestIds.HEADER, "setup");
        List<HttpResponse<String>> responses = List.of(
                send(null, "GET", "/v1/health", RequestIds.HEADER, rid),
                send(null, "GET", "/v1/health/ready", RequestIds.HEADER, rid),
                send(null, "GET", "/v1/openapi.yaml", RequestIds.HEADER, rid),
                send(admin, "GET", "/v1/offering", RequestIds.HEADER, rid),
                send(admin, "PUT", "/v1/offering/enrollments/s1", RequestIds.HEADER, rid),
                send(admin, "PUT", "/v1/offering/enrollments/%20", RequestIds.HEADER, rid),
                send(null, "GET", "/v1/offering", RequestIds.HEADER, rid),
                send(HttpTestAuth.token("a", "LEARNER"), "GET", "/v1/offering", RequestIds.HEADER, rid),
                send(admin, "GET", "/v1/nope", RequestIds.HEADER, rid),
                send(admin, "POST", "/v1/offering", RequestIds.HEADER, rid));
        for (HttpResponse<String> res : responses) {
            assertEquals(rid, id(res), res.uri().toString());
        }
        assertEquals(List.of(200, 200, 200, 200, 201, 400, 401, 403, 404, 405),
                responses.stream().map(HttpResponse::statusCode).toList());
    }

    @Test
    void anUnsafeInboundIdIsReplacedNotEchoed() throws Exception {
        for (String bad : List.of("has space", "quo\"te", "x".repeat(65), "{\"a\":1}", "a;b", "<b>", "a%0Ab", "", "caf\u00E9")) {
            HttpResponse<String> res;
            try {
                res = send(null, "GET", "/v1/health", RequestIds.HEADER, bad);
            } catch (IllegalArgumentException e) {
                continue; // the client itself refuses this value; the raw-socket test covers what it cannot send
            }
            String got = id(res);
            assertNotEquals(bad, got);
            assertTrue(isUuid(got), bad + " -> " + got);
        }
        // exactly 64 characters is still safe
        String max = "m".repeat(64);
        assertEquals(max, id(send(null, "GET", "/v1/health", RequestIds.HEADER, max)));
    }

    @Test
    void severalRequestIdHeadersAreNotTrusted() throws Exception {
        HttpResponse<String> res = send(null, "GET", "/v1/health", RequestIds.HEADER, "one", RequestIds.HEADER, "two");
        String got = id(res);
        assertTrue(isUuid(got), got);
    }

    @Test
    void aRawInjectionAttemptInTheRequestIdNeverReachesTheResponseOrTheLog() throws Exception {
        String injected = "ok\\\" ,\"level\":\"ERROR\",\"message\":\"forged";
        String raw = rawGet("GET /v1/health HTTP/1.1", RequestIds.HEADER + ": " + injected + "\u00e9");
        assertTrue(raw.startsWith("HTTP/1.1 200"), raw);
        assertFalse(raw.contains("forged"), raw);
        String echoed = raw.lines().filter(l -> l.toLowerCase().startsWith("x-request-id:")).findFirst().orElseThrow();
        assertTrue(isUuid(echoed.substring(echoed.indexOf(':') + 1).trim()), echoed);
        accessLinesFor(List.of(echoed.substring(echoed.indexOf(':') + 1).trim()));
        for (JsonNode n : lines()) {
            assertTrue(isUuid(n.get("requestId").asText()));
            assertNotEquals("forged", n.get("message").asText());
        }
    }

    // ---- The access line ----

    @Test
    void exactlyOneAccessLineIsWrittenPerRequestWithTheRequestId() throws Exception {
        send(admin, "PUT", "/v1/learners/s1?completedCourses=CS101");
        List<HttpResponse<String>> responses = List.of(
                send(null, "GET", "/v1/health"),
                send(admin, "GET", "/v1/offering"),
                send(admin, "PUT", "/v1/offering/enrollments/s1"),
                send(null, "GET", "/v1/offering"),
                send(admin, "GET", "/v1/nope"),
                send(admin, "POST", "/v1/offering"));
        List<JsonNode> access = accessLinesFor(ids(responses));
        for (int i = 0; i < responses.size(); i++) {
            JsonNode a = access.get(i);
            HttpResponse<String> res = responses.get(i);
            assertEquals(id(res), a.get("requestId").asText());
            assertEquals(res.statusCode(), a.get("status").asInt());
            assertEquals(res.request().method(), a.get("method").asText());
            assertEquals(i == 0 ? "DEBUG" : "INFO", a.get("level").asText(), "only the successful health probe is DEBUG");
            assertEquals(WaitlistHttpServer.class.getName(), a.get("logger").asText());
            assertTrue(a.get("durationMs").isIntegralNumber() && a.get("durationMs").asLong() >= 0);
            assertTrue(java.time.Instant.parse(a.get("time").asText()) != null);
        }
        assertEquals("/v1/health", access.get(0).get("route").asText());
        assertEquals("/v1/offering", access.get(1).get("route").asText());
        assertEquals("/v1/offering/enrollments/{learnerId}", access.get(2).get("route").asText());
        assertEquals("unmatched", access.get(4).get("route").asText());
        assertEquals("/v1/offering", access.get(5).get("route").asText());
        assertFalse(access.get(0).has("subject"), "public route, no caller");
        assertFalse(access.get(3).has("subject"), "401: nobody is authenticated");
        assertEquals("admin-1", access.get(1).get("subject").asText());
    }

    @Test
    void successfulProbesAreDebugAndFailedOrOtherRequestsAreInfo() throws Exception {
        var notReady = new WaitlistHttpServer(HttpTestAuth.verifier(), HttpTestAuth.secured(
                new InMemoryCourseOfferingService(new OfferingConfig("CS201", 2, java.util.Set.of("CS101")),
                        new InMemoryLearnerDirectory()), new InMemoryLearnerDirectory()),
                () -> false, new InetSocketAddress(InetAddress.getLoopbackAddress(), 0));
        notReady.start();
        try {
            HttpResponse<String> unavailable = client.send(HttpRequest.newBuilder(
                    URI.create("http://127.0.0.1:" + notReady.port() + "/v1/health/ready")).build(),
                    HttpResponse.BodyHandlers.ofString());
            List<HttpResponse<String>> responses = List.of(
                    send(null, "GET", "/v1/health"), send(null, "GET", "/v1/health/ready"),
                    send(admin, "POST", "/v1/health"), unavailable, send(null, "GET", "/v1/openapi.yaml"));
            assertEquals(List.of(200, 200, 405, 503, 200), responses.stream().map(HttpResponse::statusCode).toList());
            List<JsonNode> access = accessLinesFor(ids(responses));
            assertEquals(List.of("DEBUG", "DEBUG", "INFO", "INFO", "INFO"),
                    access.stream().map(n -> n.get("level").asText()).toList());
        } finally {
            notReady.stop();
        }
    }

    @Test
    void theAccessLineCarriesNoRawPathLearnerIdQueryOrMethodToken() throws Exception {
        String secretId = "learner-4711-secret";
        List<HttpResponse<String>> responses = List.of(
                send(admin, "PUT", "/v1/learners/" + secretId + "?completedCourses=TOPSECRETCOURSE"),
                send(admin, "PUT", "/v1/offering/enrollments/" + secretId),
                send(admin, "GET", "/v1/not-a-route/" + secretId + "%0Aforged"));
        String raw = rawGet("FOO /v1/offering/" + secretId + " HTTP/1.1", "Authorization: Bearer " + admin);
        assertTrue(raw.startsWith("HTTP/1.1 "), raw);
        String rawId = raw.lines().filter(l -> l.toLowerCase().startsWith("x-request-id:")).findFirst().orElseThrow();
        List<String> requestIds = new ArrayList<>(ids(responses));
        requestIds.add(rawId.substring(rawId.indexOf(':') + 1).trim());
        List<JsonNode> access = accessLinesFor(requestIds);
        assertEquals("/v1/learners/{learnerId}", access.get(0).get("route").asText());
        assertEquals("/v1/offering/enrollments/{learnerId}", access.get(1).get("route").asText());
        assertEquals("unmatched", access.get(2).get("route").asText());
        assertEquals("OTHER", access.get(3).get("method").asText());
        for (JsonNode a : access) {
            assertFalse(a.toString().contains(secretId) || a.toString().contains("TOPSECRET"), a.toString());
        }
    }

    @Test
    void theRequestIdIsOnTheDecisionLinesOfThatRequest() throws Exception {
        send(admin, "PUT", "/v1/learners/s1?completedCourses=CS101");
        captured.clear(); // decision lines are written before the response, so none of the setup's can arrive late
        HttpResponse<String> allowed = send(admin, "PUT", "/v1/offering/enrollments/s1");
        HttpResponse<String> denied = send(HttpTestAuth.token("a", "LEARNER"), "PUT", "/v1/offering/enrollments/other");
        HttpResponse<String> read = send(admin, "GET", "/v1/offering"); // a DEBUG decision line
        assertEquals(403, denied.statusCode());
        List<JsonNode> decisions = lines().stream().filter(n -> n.get("logger").asText().equals(SECURED_LOGGER)).toList();
        assertEquals(3, decisions.size(), captured.toString());
        assertEquals(id(allowed), decisions.get(0).get("requestId").asText());
        assertEquals(id(denied), decisions.get(1).get("requestId").asText());
        assertEquals(id(read), decisions.get(2).get("requestId").asText());
        assertTrue(decisions.get(0).get("message").asText().startsWith("access decision subject=\"admin-1\" operation=ENROLL"));
        assertEquals("a", decisions.get(1).get("subject").asText());
        assertTrue(decisions.get(1).get("message").asText().contains("outcome=DENIED permission=ENROLLMENT_ANY"),
                decisions.get(1).get("message").asText());
    }

    @Test
    void anUnhandledErrorLineCarriesTheRequestId() throws Exception {
        var failing = new WaitlistHttpServer(HttpTestAuth.verifier(),
                HttpTestAuth.secured(WaitlistHttpApiTest.throwing(CourseOfferingService.class),
                        WaitlistHttpApiTest.throwing(LearnerRegistry.class)),
                new InetSocketAddress(InetAddress.getLoopbackAddress(), 0));
        failing.start();
        try {
            HttpResponse<String> res = client.send(HttpRequest.newBuilder(
                            URI.create("http://127.0.0.1:" + failing.port() + "/v1/offering"))
                    .header("Authorization", "Bearer " + admin).build(), HttpResponse.BodyHandlers.ofString());
            assertEquals(500, res.statusCode());
            List<JsonNode> errors = lines().stream().filter(n -> n.get("level").asText().equals("ERROR")).toList();
            assertEquals(1, errors.size(), captured.toString());
            assertEquals(id(res), errors.get(0).get("requestId").asText());
            assertFalse(captured.toString().contains("injected failure"), "no exception message in the log");
            List<JsonNode> access = accessLinesFor(List.of(id(res)));
            assertEquals(500, access.get(0).get("status").asInt());
        } finally {
            failing.stop();
        }
    }

    // ---- Hostile subject ----

    @Test
    void aHostileSubjectKeepsEveryLineValidJsonAndOnOneLine() throws Exception {
        String subject = "evil\"\nname\r\n{\"level\":\"ERROR\",\"message\":\"forged\"}\u2028\\";
        String token = HttpTestAuth.token(subject, "ADMIN");
        HttpResponse<String> res = send(token, "GET", "/v1/offering");
        assertEquals(200, res.statusCode());
        accessLinesFor(List.of(id(res)));
        List<JsonNode> all = lines(); // each parsed as one line of valid JSON
        assertEquals(2, all.size(), captured.toString()); // decision line (DEBUG) and access line
        for (JsonNode n : all) {
            assertEquals(id(res), n.get("requestId").asText());
            assertEquals(LogSanitizer.sanitize(subject), n.get("subject").asText());
            assertFalse(n.get("subject").asText().contains("\n"), "the sanitizer already escaped the newline");
            assertTrue(List.of("INFO", "DEBUG").contains(n.get("level").asText()));
            assertNotEquals("forged", n.get("message").asText());
        }
    }

    // ---- No secrets ----

    @Test
    void noTokenAuthorizationHeaderOrSecretIsEverLogged() throws Exception {
        String learner = HttpTestAuth.token("a", "LEARNER");
        String bad = admin + "x";
        send(admin, "GET", "/v1/offering");
        send(learner, "GET", "/v1/offering");
        send(bad, "GET", "/v1/offering");
        send("not.a.jwt", "GET", "/v1/offering");
        send(null, "GET", "/v1/offering");
        send(admin, "PUT", "/v1/offering/enrollments/a");
        send(learner, "PUT", "/v1/offering/enrollments/a");
        String all = String.join("", captured);
        assertFalse(captured.isEmpty());
        for (String secret : List.of(admin, learner, bad, "not.a.jwt", HttpTestAuth.SECRET)) {
            assertFalse(all.contains(secret), "a credential appeared in the log");
        }
        String lower = all.toLowerCase();
        assertFalse(lower.contains("authorization") || lower.contains("bearer"), "no header text in the log");
        // the token's three dot-separated segments never appear either
        for (String segment : admin.split("\\.")) {
            assertFalse(all.contains(segment));
        }
    }

    // ---- Contract ----

    @Test
    void theContractDeclaresTheHeaderOnEveryResponseAndTheValidatorAcceptsTheRealOnes() throws Exception {
        OpenAPI api = OpenApiContract.parse(OpenApiContract.specText()).getOpenAPI();
        Map<String, ApiResponse> shared = api.getComponents().getResponses();
        assertTrue(api.getComponents().getHeaders().containsKey("XRequestId"));
        int checked = 0;
        for (Map.Entry<String, PathItem> path : api.getPaths().entrySet()) {
            for (Map.Entry<PathItem.HttpMethod, Operation> op : path.getValue().readOperationsMap().entrySet()) {
                for (Map.Entry<String, ApiResponse> r : op.getValue().getResponses().entrySet()) {
                    ApiResponse response = r.getValue();
                    if (response.get$ref() != null) {
                        response = shared.get(response.get$ref().substring(response.get$ref().lastIndexOf('/') + 1));
                    }
                    assertTrue(response.getHeaders() != null && response.getHeaders().containsKey(RequestIds.HEADER),
                            op.getKey() + " " + path.getKey() + " " + r.getKey() + " lacks X-Request-Id");
                    checked++;
                }
            }
        }
        assertTrue(checked >= 25, "checked " + checked);

        send(admin, "PUT", "/v1/learners/s1?completedCourses=CS101");
        String learner = HttpTestAuth.token("a", "LEARNER");
        String[][] exchanges = {
                {"GET", "/v1/health", null}, {"GET", "/v1/health/ready", null}, {"GET", "/v1/offering", admin},
                {"PUT", "/v1/offering/enrollments/s1", admin}, {"GET", "/v1/offering", null},
                {"GET", "/v1/offering", learner}, {"PUT", "/v1/learners/a?completedCourses=", learner},
        };
        for (String[] e : exchanges) {
            HttpResponse<String> res = send(e[2], e[0], e[1]);
            Map<String, String> headers = new java.util.HashMap<>();
            headers.put(RequestIds.HEADER, id(res));
            res.headers().firstValue("WWW-Authenticate").ifPresent(v -> headers.put("WWW-Authenticate", v));
            var report = OpenApiContract.validate(e[0], e[1], res.statusCode(),
                    res.headers().firstValue("Content-Type").orElse(null), res.body(), headers);
            assertFalse(report.hasErrors(), e[0] + " " + e[1] + ": " + OpenApiContract.describe(report));
        }
        // a malformed id is rejected by the declared schema
        var report = OpenApiContract.validate("GET", "/v1/health", 200, "application/json; charset=utf-8",
                "{\"status\":\"UP\"}", Map.of(RequestIds.HEADER, "bad id"));
        assertTrue(report.hasErrors());
    }

    // ---- Raw socket (the HTTP client cannot send these) ----

    private String rawGet(String requestLine, String extraHeaderLine) throws Exception {
        try (Socket socket = new Socket(InetAddress.getLoopbackAddress(), server.port())) {
            socket.getOutputStream().write((requestLine + "\r\nHost: localhost\r\n" + extraHeaderLine
                    + "\r\nConnection: close\r\n\r\n").getBytes(StandardCharsets.ISO_8859_1));
            socket.getOutputStream().flush();
            return new String(socket.getInputStream().readAllBytes(), StandardCharsets.ISO_8859_1);
        }
    }
}
