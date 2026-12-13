package com.assessment.waitlist.http;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.assessment.waitlist.api.CourseOfferingService;
import com.assessment.waitlist.api.LearnerRegistry;
import com.assessment.waitlist.logging.JsonLogFormatter;
import com.assessment.waitlist.logging.RequestIds;
import com.assessment.waitlist.model.OfferingConfig;
import com.assessment.waitlist.observability.Telemetry;
import com.assessment.waitlist.observability.TestTelemetry;
import com.assessment.waitlist.security.SecuredWaitlistService;
import com.assessment.waitlist.service.InMemoryCourseOfferingService;
import com.assessment.waitlist.service.InMemoryLearnerDirectory;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.opentelemetry.api.common.Attributes;
import io.opentelemetry.api.trace.SpanKind;
import io.opentelemetry.api.trace.StatusCode;
import io.opentelemetry.sdk.metrics.data.HistogramPointData;
import io.opentelemetry.sdk.trace.data.SpanData;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import java.util.regex.Pattern;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * H2-03: the metrics and spans of real requests, recorded into an in-memory SDK. No collector and no agent: the
 * service's own instruments go through {@link Telemetry}, which tests construct with a test SDK.
 */
class TelemetryHttpTest {
    private static final String ENROLLMENTS = "/v1/offering/enrollments/";
    private static final String ENROLL_ROUTE = "/v1/offering/enrollments/{learnerId}";
    private static final Pattern SPAN_NAMES = Pattern.compile(
            "(GET|PUT|DELETE|POST|HEAD|OPTIONS|PATCH|TRACE|CONNECT|OTHER) (/v1/[A-Za-z/{}.]+|unmatched)"
                    + "|SecuredWaitlistService\\.[A-Z_]+");

    private final TestTelemetry t = new TestTelemetry();
    private final String admin = HttpTestAuth.admin();
    private WaitlistHttpServer server;
    private HttpClient client;
    private String base;

    @BeforeEach
    void start() throws Exception {
        server = serverOver(new InMemoryLearnerDirectory(), 2, t.telemetry);
        server.start();
        client = HttpClient.newHttpClient();
        base = "http://127.0.0.1:" + server.port();
    }

    @AfterEach
    void stop() {
        server.stop();
        t.close();
    }

    private static WaitlistHttpServer serverOver(InMemoryLearnerDirectory directory, int capacity, Telemetry telemetry)
            throws Exception {
        var service = new InMemoryCourseOfferingService(new OfferingConfig("CS201", capacity, Set.of("CS101")), directory);
        return new WaitlistHttpServer(HttpTestAuth.verifier(), new SecuredWaitlistService(service, directory, telemetry),
                () -> true, new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), telemetry);
    }

    private HttpResponse<String> send(String token, String method, String path, String... headers) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(base + path))
                .method(method, HttpRequest.BodyPublishers.noBody());
        if (token != null) {
            b.header("Authorization", "Bearer " + token);
        }
        if (headers.length % 2 != 0) {
            throw new IllegalArgumentException("Headers must be provided as name/value pairs.");
        }
        for (int i = 0; i < headers.length; i += 2) {
            b.header(headers[i], headers[i + 1]);
        }
        return client.send(b.build(), HttpResponse.BodyHandlers.ofString());
    }

    /** A documented exchange: validated against openapi.yaml, as every HTTP test exchange is. */
    private HttpResponse<String> call(String token, String method, String path, int expected) throws Exception {
        HttpResponse<String> res = send(token, method, path);
        OpenApiContract.assertConforms(method, path, res.statusCode(),
                res.headers().firstValue("Content-Type").orElse(null), res.body(), OpenApiContract.headers(res));
        assertEquals(expected, res.statusCode(), method + " " + path + " " + res.body());
        return res;
    }

    private void learner(String id, String courses) throws Exception {
        call(admin, "PUT", "/v1/learners/" + id + "?completedCourses=" + courses, 200);
    }

    private long enrolls(String status) {
        return t.sum("waitlist.enroll.requests", Attributes.of(Telemetry.STATUS, status));
    }

    private long drops(String status) {
        return t.sum("waitlist.drop.requests", Attributes.of(Telemetry.STATUS, status));
    }

    private String rawRequest(String requestLine, String... headerLines) throws Exception {
        try (Socket socket = new Socket(InetAddress.getLoopbackAddress(), server.port())) {
            StringBuilder req = new StringBuilder(requestLine).append("\r\nHost: localhost\r\n");
            for (String h : headerLines) {
                req.append(h).append("\r\n");
            }
            req.append("Connection: close\r\n\r\n");
            socket.getOutputStream().write(req.toString().getBytes(StandardCharsets.ISO_8859_1));
            socket.getOutputStream().flush();
            return new String(socket.getInputStream().readAllBytes(), StandardCharsets.ISO_8859_1);
        }
    }

    // ---- Counters ----

    @Test
    void enrollRequestsAreCountedByResultStatus() throws Exception {
        for (String id : List.of("s1", "s2", "s3", "s4")) {
            learner(id, "CS101");
        }
        learner("weak", "");
        call(admin, "PUT", ENROLLMENTS + "s1", 201);
        call(admin, "PUT", ENROLLMENTS + "s2", 201);
        call(admin, "PUT", ENROLLMENTS + "s3", 202);
        call(admin, "PUT", ENROLLMENTS + "s4", 202);
        call(admin, "PUT", ENROLLMENTS + "s1", 409);
        call(admin, "PUT", ENROLLMENTS + "s3", 409);
        call(admin, "PUT", ENROLLMENTS + "weak", 422);
        call(admin, "PUT", ENROLLMENTS + "ghost", 404);
        call(admin, "PUT", ENROLLMENTS + "%20x", 400);
        call(HttpTestAuth.token("a", "LEARNER"), "PUT", ENROLLMENTS + "s4", 403); // denied: no result, not counted
        call(null, "PUT", ENROLLMENTS + "s4", 401);

        assertEquals(2, enrolls("ENROLLED"));
        assertEquals(2, enrolls("WAITLISTED"));
        assertEquals(1, enrolls("ALREADY_ENROLLED"));
        assertEquals(1, enrolls("ALREADY_WAITLISTED"));
        assertEquals(1, enrolls("PREREQUISITE_NOT_MET"));
        assertEquals(1, enrolls("LEARNER_NOT_FOUND"));
        assertEquals(1, enrolls("INVALID_REQUEST"));
        long total = t.metric("waitlist.enroll.requests").orElseThrow().getLongSumData().getPoints().stream()
                .mapToLong(p -> p.getValue()).sum();
        assertEquals(9, total);
        assertTrue(t.metric("waitlist.drop.requests").isEmpty());
        assertTrue(t.metric("waitlist.promotions").isEmpty());
    }

    @Test
    void dropsCountPromotionsAndSkippedLearners() throws Exception {
        for (String id : List.of("s1", "s2", "w1", "w2", "w3")) {
            learner(id, "CS101");
        }
        for (String id : List.of("s1", "s2")) {
            call(admin, "PUT", ENROLLMENTS + id, 201);
        }
        for (String id : List.of("w1", "w2", "w3")) {
            call(admin, "PUT", ENROLLMENTS + id, 202);
        }
        learner("w1", ""); // no longer eligible: skipped but kept at promotion
        learner("w2", "");

        HttpResponse<String> drop = call(admin, "DELETE", ENROLLMENTS + "s1", 200);
        assertTrue(drop.body().contains("\"promotedLearnerId\":\"w3\""), drop.body());
        assertEquals(1, drops("DROPPED"));
        assertEquals(1, t.sum("waitlist.promotions", Attributes.empty()));
        assertEquals(2, t.sum("waitlist.skipped_learners", Attributes.empty()));

        call(admin, "DELETE", ENROLLMENTS + "w1", 200); // leaving the waitlist never promotes
        assertEquals(1, drops("REMOVED_FROM_WAITLIST"));
        assertEquals(1, t.sum("waitlist.promotions", Attributes.empty()));

        call(admin, "DELETE", ENROLLMENTS + "s2", 200); // a seat frees, the only waiter (w2) is still ineligible
        assertEquals(2, drops("DROPPED"));
        assertEquals(1, t.sum("waitlist.promotions", Attributes.empty()));
        assertEquals(3, t.sum("waitlist.skipped_learners", Attributes.empty()));

        call(admin, "DELETE", ENROLLMENTS + "ghost", 404);
        assertEquals(1, drops("NOT_ENROLLED"));
    }

    // ---- Duration histogram ----

    @Test
    void durationsAreRecordedByRouteTemplateMethodAndStatusClass() throws Exception {
        learner("s1", "CS101");
        call(null, "GET", "/v1/health", 200);
        call(admin, "GET", "/v1/offering", 200);
        call(null, "GET", "/v1/offering", 401);
        call(admin, "PUT", ENROLLMENTS + "s1", 201);
        call(admin, "PUT", ENROLLMENTS + "ghost", 404);
        t.awaitServerSpans(6);
        List<HistogramPointData> points = t.histogram("waitlist.http.server.duration");
        assertEquals(1, point(points, "/v1/learners/{learnerId}", "PUT", "2xx").getCount());
        assertEquals(1, point(points, "/v1/health", "GET", "2xx").getCount());
        assertEquals(1, point(points, "/v1/offering", "GET", "2xx").getCount());
        assertEquals(1, point(points, "/v1/offering", "GET", "4xx").getCount());
        assertEquals(1, point(points, ENROLL_ROUTE, "PUT", "2xx").getCount());
        assertEquals(1, point(points, ENROLL_ROUTE, "PUT", "4xx").getCount());
        assertEquals(6, points.size(), points.toString());
    }

    private static HistogramPointData point(List<HistogramPointData> points, String route, String method, String cls) {
        Attributes want = Attributes.of(Telemetry.HTTP_ROUTE, route, Telemetry.HTTP_METHOD, method,
                Telemetry.STATUS_CLASS, cls);
        return points.stream().filter(p -> p.getAttributes().equals(want)).findFirst()
                .orElseThrow(() -> new AssertionError("no point " + want + " in " + points));
    }

    // ---- No personal data, bounded cardinality ----

    @Test
    void noLearnerIdSubjectTokenPathQueryOrHeaderValueReachesAnyTelemetry() throws Exception {
        String secretId = "learner-4711-secret";
        String other = "other-0815-secret";
        String learnerToken = HttpTestAuth.token(secretId, "LEARNER");
        call(admin, "PUT", "/v1/learners/" + secretId + "?completedCourses=TOPSECRETCOURSE,CS101", 200);
        call(learnerToken, "PUT", ENROLLMENTS + secretId, 201);
        call(learnerToken, "PUT", ENROLLMENTS + other, 403);
        call(learnerToken, "DELETE", ENROLLMENTS + secretId, 200);
        send(admin, "GET", "/v1/not-a-route/" + secretId + "%0Aforged", RequestIds.HEADER, "reqid-secret-1",
                "User-Agent", "agent-secret-ua", "baggage", "k=baggage-secret");
        String raw = rawRequest("FOOBAR /v1/offering/" + secretId + " HTTP/1.1", "Authorization: Bearer " + admin);
        assertTrue(raw.startsWith("HTTP/1.1 404"), raw);
        call(admin + "x", "GET", "/v1/offering", 401);
        t.awaitServerSpans(7);

        String all = t.everything();
        List<String> forbidden = new ArrayList<>(List.of(secretId, other, "TOPSECRET", "forged", "not-a-route",
                "reqid-secret", "agent-secret", "baggage-secret", "FOOBAR", "admin-1", HttpTestAuth.SECRET,
                admin, learnerToken));
        forbidden.addAll(List.of(admin.split("\\.")));
        forbidden.addAll(List.of(learnerToken.split("\\.")));
        for (String s : forbidden) {
            assertFalse(all.contains(s), "telemetry contains a forbidden value");
        }
        for (SpanData s : t.spans.getFinishedSpanItems()) {
            assertTrue(SPAN_NAMES.matcher(s.getName()).matches(), s.getName());
        }
    }

    @Test
    void unknownRoutesAndMethodsShareOneBoundedSeries() throws Exception {
        for (int i = 0; i < 20; i++) {
            send(admin, "GET", "/v1/x/" + UUID.randomUUID());
        }
        for (String method : List.of("FOOA", "FOOB", "FOOC", "PROPFIND", "BREW")) {
            assertTrue(rawRequest(method + " /v1/health/" + UUID.randomUUID() + " HTTP/1.1").startsWith("HTTP/1.1 404"));
        }
        t.awaitServerSpans(25);
        List<HistogramPointData> points = t.histogram("waitlist.http.server.duration");
        assertEquals(20, point(points, "unmatched", "GET", "4xx").getCount());
        assertEquals(5, point(points, "unmatched", "OTHER", "4xx").getCount());
        assertEquals(2, points.size(), points.toString());
        Set<String> names = new HashSet<>();
        t.finished(SpanKind.SERVER).forEach(s -> names.add(s.getName()));
        assertEquals(Set.of("GET unmatched", "OTHER unmatched"), names);
    }

    // ---- Spans ----

    private static SpanData serverSpan(List<SpanData> servers, String name) {
        return servers.stream().filter(s -> s.getName().equals(name)).findFirst()
                .orElseThrow(() -> new AssertionError("no span " + name + " in " + servers));
    }

    @Test
    void theServerSpanContinuesTheCallersTraceAndParentsTheOperationSpan() throws Exception {
        String traceId = "4bf92f3577b34da6a3ce929d0e0e4736";
        learner("s1", "CS101");
        HttpResponse<String> res = send(admin, "PUT", ENROLLMENTS + "s1",
                "traceparent", "00-" + traceId + "-00f067aa0ba902b7-01");
        assertEquals(201, res.statusCode());
        SpanData server = serverSpan(t.awaitServerSpans(2), "PUT " + ENROLL_ROUTE);
        assertEquals("PUT " + ENROLL_ROUTE, server.getName());
        assertEquals(traceId, server.getTraceId());
        assertEquals("00f067aa0ba902b7", server.getParentSpanId());
        assertEquals(201L, server.getAttributes().get(Telemetry.HTTP_STATUS_CODE));
        assertEquals(StatusCode.UNSET, server.getStatus().getStatusCode());
        SpanData op = t.finished(SpanKind.INTERNAL).stream()
                .filter(s -> s.getName().equals("SecuredWaitlistService.ENROLL")).findFirst().orElseThrow();
        assertEquals(server.getSpanId(), op.getParentSpanId());
        assertEquals(traceId, op.getTraceId());
        assertEquals("ENROLLED", op.getAttributes().get(Telemetry.OUTCOME));
    }

    @Test
    void anUnhandledErrorMarksBothSpansFailedWithoutTheExceptionMessage() throws Exception {
        var failing = new WaitlistHttpServer(HttpTestAuth.verifier(), new SecuredWaitlistService(
                WaitlistHttpApiTest.throwing(CourseOfferingService.class),
                WaitlistHttpApiTest.throwing(LearnerRegistry.class), t.telemetry),
                () -> true, new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), t.telemetry);
        failing.start();
        try {
            HttpResponse<String> res = client.send(HttpRequest.newBuilder(
                    URI.create("http://127.0.0.1:" + failing.port() + "/v1/offering"))
                    .header("Authorization", "Bearer " + admin).build(), HttpResponse.BodyHandlers.ofString());
            assertEquals(500, res.statusCode());
            SpanData server = t.awaitServerSpans(1).get(0);
            assertEquals(StatusCode.ERROR, server.getStatus().getStatusCode());
            assertEquals("500", server.getAttributes().get(Telemetry.ERROR_TYPE));
            SpanData op = t.finished(SpanKind.INTERNAL).get(0);
            assertEquals("ERROR", op.getAttributes().get(Telemetry.OUTCOME));
            assertEquals(IllegalStateException.class.getName(), op.getAttributes().get(Telemetry.ERROR_TYPE));
            assertFalse(t.everything().contains("injected failure"));
            assertEquals(1, point(t.histogram("waitlist.http.server.duration"), "/v1/offering", "GET", "5xx").getCount());
        } finally {
            failing.stop();
        }
    }

    // ---- Without an SDK ----

    @Test
    void theApiWorksUnchangedWithoutAnSdk() throws Exception {
        List<WaitlistHttpServer> servers = List.of(
                serverOver(new InMemoryLearnerDirectory(), 1, Telemetry.noop()),
                new WaitlistHttpServer(HttpTestAuth.verifier(), HttpTestAuth.secured(
                        new InMemoryCourseOfferingService(new OfferingConfig("CS201", 1, Set.of()),
                                new InMemoryLearnerDirectory()), new InMemoryLearnerDirectory()),
                        new InetSocketAddress(InetAddress.getLoopbackAddress(), 0)));
        for (WaitlistHttpServer s : servers) {
            s.start();
            try {
                base = "http://127.0.0.1:" + s.port();
                call(null, "GET", "/v1/health", 200);
                call(admin, "PUT", "/v1/learners/s1?completedCourses=CS101", 200);
                call(admin, "GET", "/v1/offering", 200);
                send(admin, "GET", "/v1/nope");
            } finally {
                s.stop();
            }
        }
        assertTrue(t.spans.getFinishedSpanItems().isEmpty(), "nothing went to the test SDK");
    }

    // ---- Log correlation ----

    @Test
    void logLinesCarryTheIdsOfTheSpanCurrentWhenTheyWereWritten() throws Exception {
        ObjectMapper json = new ObjectMapper();
        List<String> captured = new CopyOnWriteArrayList<>();
        JsonLogFormatter formatter = new JsonLogFormatter();
        Handler capture = new Handler() {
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
        capture.setLevel(Level.ALL);
        Logger root = Logger.getLogger("");
        root.addHandler(capture);
        try {
            learner("s1", "CS101");
            HttpResponse<String> res = send(admin, "PUT", ENROLLMENTS + "s1");
            assertEquals(201, res.statusCode());
            String requestId = res.headers().firstValue(RequestIds.HEADER).orElseThrow();
            SpanData server = serverSpan(t.awaitServerSpans(2), "PUT " + ENROLL_ROUTE);
            SpanData op = t.finished(SpanKind.INTERNAL).stream()
                    .filter(s -> s.getName().equals("SecuredWaitlistService.ENROLL")).findFirst().orElseThrow();
            Logger.getLogger("test.outside").info("outside any request");

            List<JsonNode> lines = new ArrayList<>();
            for (String line : captured) {
                lines.add(json.readTree(line));
            }
            JsonNode access = lines.stream().filter(n -> n.get("message").asText().equals("access")
                    && requestId.equals(n.path("requestId").asText())).findFirst().orElseThrow();
            assertEquals(server.getTraceId(), access.get("trace_id").asText());
            assertEquals(server.getSpanId(), access.get("span_id").asText());
            JsonNode decision = lines.stream().filter(n -> n.get("logger").asText()
                    .equals(SecuredWaitlistService.class.getName()) && requestId.equals(n.path("requestId").asText()))
                    .findFirst().orElseThrow();
            assertEquals(op.getTraceId(), decision.get("trace_id").asText());
            assertEquals(op.getSpanId(), decision.get("span_id").asText());
            JsonNode outside = lines.stream().filter(n -> n.get("logger").asText().equals("test.outside"))
                    .findFirst().orElseThrow();
            assertFalse(outside.has("trace_id") || outside.has("span_id"));
        } finally {
            root.removeHandler(capture);
        }
    }
}
