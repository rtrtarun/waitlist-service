package com.assessment.waitlist.observability;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.assessment.waitlist.model.DropResult;
import com.assessment.waitlist.model.DropStatus;
import com.assessment.waitlist.model.EnrollResult;
import com.assessment.waitlist.model.EnrollStatus;
import io.opentelemetry.api.OpenTelemetry;
import io.opentelemetry.api.common.Attributes;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.SpanContext;
import io.opentelemetry.api.trace.SpanKind;
import io.opentelemetry.api.trace.StatusCode;
import io.opentelemetry.sdk.metrics.data.HistogramPointData;
import io.opentelemetry.sdk.metrics.data.MetricData;
import io.opentelemetry.sdk.metrics.data.MetricDataType;
import io.opentelemetry.sdk.trace.data.SpanData;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/** H2-03: the instruments, the server span and the operation span, over an in-memory SDK. */
class TelemetryTest {
    private static final String TRACE_ID = "4bf92f3577b34da6a3ce929d0e0e4736";
    private static final String PARENT_ID = "00f067aa0ba902b7";
    private static final String TRACEPARENT = "00-" + TRACE_ID + "-" + PARENT_ID + "-01";

    private final TestTelemetry t = new TestTelemetry();

    @AfterEach
    void close() {
        assertFalse(Span.current().getSpanContext().isValid(), "a test left a span current");
        t.close();
    }

    private static EnrollResult enroll(EnrollStatus status, String learnerId) {
        return new EnrollResult(status, learnerId, Optional.of(3), Set.of("SECRET-COURSE"), "reason " + learnerId);
    }

    private static DropResult drop(DropStatus status, String promoted, List<String> skipped) {
        return new DropResult(status, "dropper-secret", Optional.ofNullable(promoted), skipped, "reason");
    }

    // ---- Counters ----

    @Test
    void everyEnrollStatusIsCountedUnderItsOwnName() {
        for (EnrollStatus s : EnrollStatus.values()) {
            for (int i = 0; i <= s.ordinal(); i++) {
                t.telemetry.recordEnroll(enroll(s, "learner-" + s + "-" + i));
            }
        }
        for (EnrollStatus s : EnrollStatus.values()) {
            assertEquals(s.ordinal() + 1, t.sum("waitlist.enroll.requests", Attributes.of(Telemetry.STATUS, s.name())), s.name());
        }
        MetricData m = t.metric("waitlist.enroll.requests").orElseThrow();
        assertEquals("{request}", m.getUnit());
        assertEquals(MetricDataType.LONG_SUM, m.getType());
        assertTrue(m.getLongSumData().isMonotonic());
        assertEquals(EnrollStatus.values().length, m.getLongSumData().getPoints().size(), "one series per status");
        assertTrue(t.metric("waitlist.drop.requests").isEmpty(), "enroll results never count as drops");
    }

    @Test
    void dropsCountTheirStatusPromotionsAndSkippedLearners() {
        t.telemetry.recordDrop(drop(DropStatus.DROPPED, "promoted-secret", List.of("skip-1-secret", "skip-2-secret")));
        assertEquals(1, t.sum("waitlist.drop.requests", Attributes.of(Telemetry.STATUS, "DROPPED")));
        assertEquals(1, t.sum("waitlist.promotions", Attributes.empty()));
        assertEquals(2, t.sum("waitlist.skipped_learners", Attributes.empty()));

        t.telemetry.recordDrop(drop(DropStatus.REMOVED_FROM_WAITLIST, null, List.of()));
        t.telemetry.recordDrop(drop(DropStatus.DROPPED, null, List.of("skip-3-secret"))); // freed seat, nobody eligible
        t.telemetry.recordDrop(drop(DropStatus.NOT_ENROLLED, null, List.of()));
        t.telemetry.recordDrop(drop(DropStatus.INVALID_REQUEST, null, List.of()));
        assertEquals(2, t.sum("waitlist.drop.requests", Attributes.of(Telemetry.STATUS, "DROPPED")));
        assertEquals(1, t.sum("waitlist.drop.requests", Attributes.of(Telemetry.STATUS, "REMOVED_FROM_WAITLIST")));
        assertEquals(1, t.sum("waitlist.drop.requests", Attributes.of(Telemetry.STATUS, "NOT_ENROLLED")));
        assertEquals(1, t.sum("waitlist.drop.requests", Attributes.of(Telemetry.STATUS, "INVALID_REQUEST")));
        assertEquals(1, t.sum("waitlist.promotions", Attributes.empty()), "only a promotion counts");
        assertEquals(3, t.sum("waitlist.skipped_learners", Attributes.empty()));
        assertEquals("{promotion}", t.metric("waitlist.promotions").orElseThrow().getUnit());
        assertEquals("{learner}", t.metric("waitlist.skipped_learners").orElseThrow().getUnit());
        assertEquals("{request}", t.metric("waitlist.drop.requests").orElseThrow().getUnit());
    }

    @Test
    void nothingFromAResultButItsStatusIsRecorded() {
        t.telemetry.recordEnroll(enroll(EnrollStatus.PREREQUISITE_NOT_MET, "enrollee-secret"));
        t.telemetry.recordDrop(drop(DropStatus.DROPPED, "promoted-secret", List.of("skip-1-secret")));
        String all = t.everything();
        for (String s : List.of("secret", "SECRET", "reason")) {
            assertFalse(all.contains(s), s + " in: " + all);
        }
    }

    @Test
    void nullResultsAreIgnored() {
        t.telemetry.recordEnroll(null);
        t.telemetry.recordDrop(null);
        assertTrue(t.collect().stream().allMatch(m -> m.getData().getPoints().isEmpty()), t.everything());
    }

    // ---- Server request: span and duration histogram ----

    @Test
    void aServerRequestRecordsItsDurationByTemplateMethodAndStatusClass() {
        try (Telemetry.ServerRequest r = t.telemetry.startServerRequest("PUT", "/v1/things/{id}", Map.of())) {
            r.setStatus(201);
        }
        try (Telemetry.ServerRequest r = t.telemetry.startServerRequest("PUT", "/v1/things/{id}", Map.of())) {
            r.setStatus(204);
        }
        try (Telemetry.ServerRequest r = t.telemetry.startServerRequest("PUT", "/v1/things/{id}", Map.of())) {
            r.setStatus(404);
        }
        List<HistogramPointData> points = t.histogram("waitlist.http.server.duration");
        assertEquals(2, points.size(), "2xx and 4xx series");
        HistogramPointData ok = point(points, "/v1/things/{id}", "PUT", "2xx");
        assertEquals(2, ok.getCount());
        assertTrue(ok.getSum() >= 0);
        assertEquals(Telemetry.DURATION_BUCKETS, ok.getBoundaries());
        assertEquals(1, point(points, "/v1/things/{id}", "PUT", "4xx").getCount());
        MetricData m = t.metric("waitlist.http.server.duration").orElseThrow();
        assertEquals("s", m.getUnit());
        assertFalse(m.getDescription().isBlank());
    }

    static HistogramPointData point(List<HistogramPointData> points, String route, String method, String statusClass) {
        Attributes want = Attributes.of(Telemetry.HTTP_ROUTE, route, Telemetry.HTTP_METHOD, method,
                Telemetry.STATUS_CLASS, statusClass);
        return points.stream().filter(p -> p.getAttributes().equals(want)).findFirst()
                .orElseThrow(() -> new AssertionError("no point " + want + " in " + points));
    }

    @Test
    void theServerSpanIsNamedFromTheTemplateAndCarriesOnlyClosedSetAttributes() {
        try (Telemetry.ServerRequest r = t.telemetry.startServerRequest("GET", "/v1/offering", Map.of())) {
            r.setStatus(200);
        }
        SpanData s = t.finished(SpanKind.SERVER).get(0);
        assertEquals("GET /v1/offering", s.getName());
        assertEquals((Attributes.builder().put(Telemetry.HTTP_METHOD, "GET").put(Telemetry.HTTP_ROUTE, "/v1/offering")
                .put(Telemetry.HTTP_STATUS_CODE, 200L).build()).asMap(), s.getAttributes().asMap());
        assertEquals(StatusCode.UNSET, s.getStatus().getStatusCode());
        assertEquals(Telemetry.SCOPE, s.getInstrumentationScopeInfo().getName());
        assertTrue(s.getEvents().isEmpty());
    }

    @Test
    void onlyServerErrorsAndMissingResponsesMarkTheServerSpanFailed() {
        for (int status : new int[] {400, 401, 403, 404, 409, 422, 500, 503, -1, 0}) {
            try (Telemetry.ServerRequest r = t.telemetry.startServerRequest("GET", "/v1/x", Map.of())) {
                r.setStatus(status);
            }
        }
        List<SpanData> spans = t.finished(SpanKind.SERVER);
        for (int i = 0; i < 6; i++) {
            assertEquals(StatusCode.UNSET, spans.get(i).getStatus().getStatusCode(), "4xx is the caller's error");
            assertFalse(spans.get(i).getAttributes().asMap().containsKey(Telemetry.ERROR_TYPE));
        }
        assertEquals("500", spans.get(6).getAttributes().get(Telemetry.ERROR_TYPE));
        assertEquals("503", spans.get(7).getAttributes().get(Telemetry.ERROR_TYPE));
        for (int i = 6; i < 10; i++) {
            assertEquals(StatusCode.ERROR, spans.get(i).getStatus().getStatusCode());
        }
        for (int i = 8; i < 10; i++) {
            assertEquals("_OTHER", spans.get(i).getAttributes().get(Telemetry.ERROR_TYPE));
            assertEquals(null, spans.get(i).getAttributes().get(Telemetry.HTTP_STATUS_CODE), "no response, no code");
        }
        assertEquals(2, point(t.histogram("waitlist.http.server.duration"), "/v1/x", "GET", "none").getCount());
    }

    @Test
    void theServerSpanContinuesTheCallersTraceWhateverTheHeaderCase() {
        for (String header : List.of("traceparent", "Traceparent", "TRACEPARENT")) {
            try (Telemetry.ServerRequest r = t.telemetry.startServerRequest("GET", "/v1/health",
                    Map.of(header, List.of(TRACEPARENT)))) {
                r.setStatus(200);
            }
        }
        for (SpanData s : t.finished(SpanKind.SERVER)) {
            assertEquals(TRACE_ID, s.getTraceId());
            assertEquals(PARENT_ID, s.getParentSpanId());
            assertTrue(s.getParentSpanContext().isRemote());
        }
    }

    @Test
    void severalOrMalformedTraceparentsStartANewTrace() {
        List<Map<String, List<String>>> carriers = List.of(
                Map.of("traceparent", List.of(TRACEPARENT, TRACEPARENT)),
                Map.of("traceparent", List.of("00-zz-yy-01")),
                Map.of("traceparent", List.of()),
                Map.of());
        for (Map<String, List<String>> headers : carriers) {
            try (Telemetry.ServerRequest r = t.telemetry.startServerRequest("GET", "/v1/health", headers)) {
                r.setStatus(200);
            }
        }
        try (Telemetry.ServerRequest r = t.telemetry.startServerRequest("GET", "/v1/health", null)) {
            r.setStatus(200);
        }
        for (SpanData s : t.finished(SpanKind.SERVER)) {
            assertNotEquals(TRACE_ID, s.getTraceId());
            assertFalse(s.getParentSpanContext().isValid(), "a root span");
        }
    }

    @Test
    void theServerSpanIsCurrentUntilClosedAndCloseIsIdempotent() {
        SpanContext inside;
        Telemetry.ServerRequest r = t.telemetry.startServerRequest("GET", "/v1/health", Map.of());
        inside = Span.current().getSpanContext();
        assertTrue(inside.isValid());
        r.setStatus(200);
        r.close();
        r.close();
        assertFalse(Span.current().getSpanContext().isValid(), "the previous context is restored");
        assertEquals(1, t.finished(SpanKind.SERVER).size());
        assertEquals(inside.getSpanId(), t.finished(SpanKind.SERVER).get(0).getSpanId());
        assertEquals(1, point(t.histogram("waitlist.http.server.duration"), "/v1/health", "GET", "2xx").getCount());
    }

    @Test
    void statusClassesAreBounded() {
        assertEquals("1xx", Telemetry.statusClass(100));
        assertEquals("2xx", Telemetry.statusClass(200));
        assertEquals("3xx", Telemetry.statusClass(399));
        assertEquals("4xx", Telemetry.statusClass(404));
        assertEquals("5xx", Telemetry.statusClass(599));
        for (int status : new int[] {-1, 0, 99, 600, 999, Integer.MAX_VALUE, Integer.MIN_VALUE}) {
            assertEquals("none", Telemetry.statusClass(status), String.valueOf(status));
        }
    }

    // ---- Operation span ----

    @Test
    void anOperationSpanNestsUnderTheRequestAndRecordsItsOutcome() {
        String serverSpanId;
        try (Telemetry.ServerRequest r = t.telemetry.startServerRequest("PUT", "/v1/x/{id}", Map.of())) {
            serverSpanId = Span.current().getSpanContext().getSpanId();
            Telemetry.OperationSpan op = t.telemetry.startOperation("Svc.ENROLL", "ENROLL");
            assertNotEquals(serverSpanId, Span.current().getSpanContext().getSpanId(), "the operation span is current");
            op.succeeded("ENROLLED");
            op.succeeded("IGNORED"); // ends once
            assertEquals(serverSpanId, Span.current().getSpanContext().getSpanId(), "the request span is current again");
            r.setStatus(201);
        }
        SpanData op = t.finished(SpanKind.INTERNAL).get(0);
        assertEquals("Svc.ENROLL", op.getName());
        assertEquals(serverSpanId, op.getParentSpanId());
        assertEquals((Attributes.of(Telemetry.OPERATION, "ENROLL", Telemetry.OUTCOME, "ENROLLED")).asMap(), op.getAttributes().asMap());
        assertEquals(StatusCode.UNSET, op.getStatus().getStatusCode());
    }

    @Test
    void aDeniedOperationNamesTheMissingPermission() {
        t.telemetry.startOperation("Svc.DROP", "DROP").denied("ENROLLMENT_ANY");
        SpanData op = t.finished(SpanKind.INTERNAL).get(0);
        assertEquals((Attributes.of(Telemetry.OPERATION, "DROP", Telemetry.OUTCOME, "DENIED",
                Telemetry.MISSING_PERMISSION, "ENROLLMENT_ANY")).asMap(), op.getAttributes().asMap());
        assertEquals(StatusCode.UNSET, op.getStatus().getStatusCode());
    }

    @Test
    void aFailedOperationRecordsTheExceptionClassNeverItsMessageOrStackTrace() {
        t.telemetry.startOperation("Svc.DROP", "DROP")
                .failed("ERROR", new IllegalStateException("Learner not on waitlist: learner-secret-77"));
        SpanData op = t.finished(SpanKind.INTERNAL).get(0);
        assertEquals("java.lang.IllegalStateException", op.getAttributes().get(Telemetry.ERROR_TYPE));
        assertEquals("ERROR", op.getAttributes().get(Telemetry.OUTCOME));
        assertEquals(StatusCode.ERROR, op.getStatus().getStatusCode());
        assertTrue(op.getEvents().isEmpty(), "no exception event");
        assertTrue(op.getStatus().getDescription().isEmpty());
        assertFalse(t.everything().contains("learner-secret-77"));
        assertFalse(t.everything().contains("not on waitlist"));
    }

    // ---- Without an SDK ----

    @Test
    void withoutAnSdkEveryCallIsANoOp() {
        for (Telemetry noop : List.of(Telemetry.noop(), new Telemetry(OpenTelemetry.noop()), Telemetry.global())) {
            assertDoesNotThrow(() -> {
                noop.recordEnroll(enroll(EnrollStatus.ENROLLED, "a"));
                noop.recordDrop(drop(DropStatus.DROPPED, "b", List.of("c")));
                try (Telemetry.ServerRequest r = noop.startServerRequest("GET", "/v1/health",
                        Map.of("traceparent", List.of(TRACEPARENT)))) {
                    r.setStatus(200);
                    noop.startOperation("Svc.SNAPSHOT", "SNAPSHOT").failed("ERROR", new RuntimeException());
                    assertFalse(Span.current().getSpanContext().isValid(), "no span exists without an SDK");
                }
            });
        }
        assertTrue(t.collect().stream().allMatch(m -> m.getData().getPoints().isEmpty()));
        assertTrue(t.spans.getFinishedSpanItems().isEmpty());
    }
}
