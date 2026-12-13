package com.assessment.waitlist.observability;

import com.assessment.waitlist.model.DropResult;
import com.assessment.waitlist.model.DropStatus;
import com.assessment.waitlist.model.EnrollResult;
import com.assessment.waitlist.model.EnrollStatus;
import io.opentelemetry.api.GlobalOpenTelemetry;
import io.opentelemetry.api.OpenTelemetry;
import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.common.Attributes;
import io.opentelemetry.api.metrics.DoubleHistogram;
import io.opentelemetry.api.metrics.LongCounter;
import io.opentelemetry.api.metrics.Meter;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.SpanKind;
import io.opentelemetry.api.trace.StatusCode;
import io.opentelemetry.api.trace.Tracer;
import io.opentelemetry.context.Context;
import io.opentelemetry.context.Scope;
import io.opentelemetry.context.propagation.TextMapGetter;
import io.opentelemetry.context.propagation.TextMapPropagator;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * The service's own metrics and spans, written through the OpenTelemetry API (H2-03). Constructed with an
 * {@link OpenTelemetry}: in production {@link #global()}, which is the OpenTelemetry Java agent's SDK when the agent
 * is attached and a no-op otherwise (then every call here costs almost nothing and exports nothing); in tests an
 * in-memory SDK.
 *
 * <p>Instruments (scope {@value #SCOPE}):
 * <ul>
 *   <li>{@code waitlist.enroll.requests} and {@code waitlist.drop.requests}: counters of the enroll and drop calls that
 *       returned a result, by {@code status} (the result status enum name)</li>
 *   <li>{@code waitlist.promotions}: waitlisted learners promoted to a seat by a drop</li>
 *   <li>{@code waitlist.skipped_learners}: waitlisted learners passed over at promotion (skipped, kept waiting)</li>
 *   <li>{@code waitlist.http.server.duration}: request duration in seconds by {@code http.route} (the route
 *       template), {@code http.request.method} and {@code status_class} ({@code 2xx} ... {@code 5xx})</li>
 * </ul>
 * one SERVER span per request ({@link #startServerRequest}) and one INTERNAL span per application operation
 * ({@link #startOperation}).
 *
 * <p>Bounded cardinality, no personal data: every attribute value comes from a closed set (enum names, route
 * templates, allow-listed methods, status codes). Learner ids, subjects, tokens, raw paths, query strings and header
 * values are never accepted here, so they cannot reach a label, an attribute or a span name. Callers pass a method
 * already reduced to the allow-list ({@code OTHER} otherwise) and a route template ({@code unmatched} otherwise).
 *
 * <p>Thread-safe and immutable; never throws into the request path.
 */
public final class Telemetry {
    /** Instrumentation scope of every instrument and span created here. */
    public static final String SCOPE = "com.assessment.waitlist";

    /** Result status of an enroll or drop call (an {@link EnrollStatus} or {@link DropStatus} name). */
    public static final AttributeKey<String> STATUS = AttributeKey.stringKey("status");
    /** Route template (semantic conventions name), or {@code unmatched}. */
    public static final AttributeKey<String> HTTP_ROUTE = AttributeKey.stringKey("http.route");
    /** Allow-listed request method (semantic conventions name), or {@code OTHER}. */
    public static final AttributeKey<String> HTTP_METHOD = AttributeKey.stringKey("http.request.method");
    /** {@code 1xx} to {@code 5xx}, or {@code none} when no response was sent. */
    public static final AttributeKey<String> STATUS_CLASS = AttributeKey.stringKey("status_class");
    /** Response status code on the server span (semantic conventions name). */
    public static final AttributeKey<Long> HTTP_STATUS_CODE = AttributeKey.longKey("http.response.status_code");
    /**
     * Why a span failed (semantic conventions name): on a server span the status code, or {@code _OTHER} when no
     * response was sent; on an operation span the exception class name.
     */
    public static final AttributeKey<String> ERROR_TYPE = AttributeKey.stringKey("error.type");
    /** Operation span: the operation's enum name. */
    public static final AttributeKey<String> OPERATION = AttributeKey.stringKey("waitlist.operation");
    /** Operation span: the outcome word, the same as in the decision log line ({@code DENIED}, a status, ...). */
    public static final AttributeKey<String> OUTCOME = AttributeKey.stringKey("waitlist.outcome");
    /** Operation span, on a denial: the permission that would have allowed the operation. */
    public static final AttributeKey<String> MISSING_PERMISSION = AttributeKey.stringKey("waitlist.missing_permission");

    /** Bucket boundaries advised by the semantic conventions for {@code http.server.request.duration}, in seconds. */
    static final List<Double> DURATION_BUCKETS =
            List.of(0.005, 0.01, 0.025, 0.05, 0.075, 0.1, 0.25, 0.5, 0.75, 1.0, 2.5, 5.0, 7.5, 10.0);

    /** Reads propagation headers (W3C {@code traceparent} by default) from the request; several values are ignored. */
    private static final TextMapGetter<Map<String, List<String>>> HEADERS = new TextMapGetter<>() {
        @Override
        public Iterable<String> keys(Map<String, List<String>> carrier) {
            return carrier.keySet();
        }

        @Override
        public String get(Map<String, List<String>> carrier, String key) {
            if (carrier == null || key == null) {
                return null;
            }
            for (Map.Entry<String, List<String>> e : carrier.entrySet()) {
                if (key.equalsIgnoreCase(e.getKey())) {
                    List<String> values = e.getValue();
                    return values != null && values.size() == 1 ? values.get(0) : null;
                }
            }
            return null;
        }
    };

    private final Tracer tracer;
    private final TextMapPropagator propagator;
    private final LongCounter enrollRequests;
    private final LongCounter dropRequests;
    private final LongCounter promotions;
    private final LongCounter skippedLearners;
    private final DoubleHistogram httpDuration;
    private final Map<EnrollStatus, Attributes> enrollAttributes = new EnumMap<>(EnrollStatus.class);
    private final Map<DropStatus, Attributes> dropAttributes = new EnumMap<>(DropStatus.class);

    public Telemetry(OpenTelemetry openTelemetry) {
        Objects.requireNonNull(openTelemetry, "openTelemetry must not be null");
        this.tracer = openTelemetry.getTracer(SCOPE);
        this.propagator = openTelemetry.getPropagators().getTextMapPropagator();
        Meter meter = openTelemetry.getMeter(SCOPE);
        this.enrollRequests = meter.counterBuilder("waitlist.enroll.requests").setUnit("{request}")
                .setDescription("Enroll calls that returned a result, by result status.").build();
        this.dropRequests = meter.counterBuilder("waitlist.drop.requests").setUnit("{request}")
                .setDescription("Drop calls that returned a result, by result status.").build();
        this.promotions = meter.counterBuilder("waitlist.promotions").setUnit("{promotion}")
                .setDescription("Waitlisted learners promoted to a seat by a drop.").build();
        this.skippedLearners = meter.counterBuilder("waitlist.skipped_learners").setUnit("{learner}")
                .setDescription("Waitlisted learners passed over at promotion (ineligible, kept on the waitlist).")
                .build();
        this.httpDuration = meter.histogramBuilder("waitlist.http.server.duration").setUnit("s")
                .setDescription("Duration of HTTP requests, by route template, method and status class.")
                .setExplicitBucketBoundariesAdvice(DURATION_BUCKETS).build();
        for (EnrollStatus s : EnrollStatus.values()) {
            enrollAttributes.put(s, Attributes.of(STATUS, s.name()));
        }
        for (DropStatus s : DropStatus.values()) {
            dropAttributes.put(s, Attributes.of(STATUS, s.name()));
        }
    }

    /** The process-wide OpenTelemetry: the agent's SDK when the agent is attached, else a no-op. */
    public static Telemetry global() {
        return new Telemetry(GlobalOpenTelemetry.get());
    }

    /** Records nothing and exports nothing. */
    public static Telemetry noop() {
        return new Telemetry(OpenTelemetry.noop());
    }

    /** Counts one enroll result by its status. Ids, reason and missing courses are never read. */
    public void recordEnroll(EnrollResult result) {
        if (result != null) {
            enrollRequests.add(1, enrollAttributes.get(result.status()));
        }
    }

    /** Counts one drop result by its status, plus its promotion and skipped learners. Ids are never read. */
    public void recordDrop(DropResult result) {
        if (result == null) {
            return;
        }
        dropRequests.add(1, dropAttributes.get(result.status()));
        if (result.promotedLearnerId().isPresent()) {
            promotions.add(1);
        }
        int skipped = result.skippedLearnerIds().size();
        if (skipped > 0) {
            skippedLearners.add(skipped);
        }
    }

    /**
     * Starts the SERVER span of one request and makes it current on this thread, continuing the caller's trace when
     * the propagation headers carry one. Close the result on the same thread once the response is sent.
     *
     * @param method  an allow-listed method name, or {@code OTHER}
     * @param route   the route template, or {@code unmatched}; never the raw path
     * @param headers the request headers; only the configured propagation headers are read, and never recorded
     */
    public ServerRequest startServerRequest(String method, String route, Map<String, List<String>> headers) {
        Context parent = headers == null ? Context.current() : propagator.extract(Context.current(), headers, HEADERS);
        Span span = tracer.spanBuilder(method + " " + route)
                .setSpanKind(SpanKind.SERVER)
                .setParent(parent)
                .setAttribute(HTTP_METHOD, method)
                .setAttribute(HTTP_ROUTE, route)
                .startSpan();
        return new ServerRequest(span, parent.with(span).makeCurrent(), method, route, System.nanoTime());
    }

    /**
     * Starts an INTERNAL span for one application operation and makes it current on this thread, so the work it does
     * (database calls traced by the agent) nests under it. End it with exactly one of the {@link OperationSpan}
     * methods, on the same thread.
     *
     * @param spanName  a fixed name chosen by the code (for example {@code SecuredWaitlistService.ENROLL})
     * @param operation the operation's enum name, recorded as {@code waitlist.operation}
     */
    public OperationSpan startOperation(String spanName, String operation) {
        Span span = tracer.spanBuilder(spanName).setSpanKind(SpanKind.INTERNAL)
                .setAttribute(OPERATION, operation).startSpan();
        return new OperationSpan(span, span.makeCurrent());
    }

    /** {@code 1xx} to {@code 5xx} for a status from 100 to 599, else {@code none} (nothing was sent). */
    static String statusClass(int status) {
        return status >= 100 && status <= 599 ? (status / 100) + "xx" : "none";
    }

    /** One request in flight: its span is current until {@link #close}, which also records the duration. */
    public final class ServerRequest implements AutoCloseable {
        private final Span span;
        private final Scope scope;
        private final String method;
        private final String route;
        private final long startNanos;
        private int status;
        private boolean closed;

        private ServerRequest(Span span, Scope scope, String method, String route, long startNanos) {
            this.span = span;
            this.scope = scope;
            this.method = method;
            this.route = route;
            this.startNanos = startNanos;
        }

        /** The response status sent (0 or less: none was sent). */
        public void setStatus(int status) {
            this.status = status;
        }

        /** Ends the span, records the duration and restores the previous context. Idempotent. */
        @Override
        public void close() {
            if (closed) {
                return;
            }
            closed = true;
            try {
                double seconds = (System.nanoTime() - startNanos) / 1_000_000_000.0;
                httpDuration.record(seconds, Attributes.of(
                        HTTP_ROUTE, route, HTTP_METHOD, method, STATUS_CLASS, statusClass(status)));
                if (status >= 100 && status <= 599) {
                    span.setAttribute(HTTP_STATUS_CODE, (long) status);
                }
                if (status >= 500 || status < 100) { // server spans: 4xx is the caller's error, not the server's
                    span.setStatus(StatusCode.ERROR);
                    span.setAttribute(ERROR_TYPE, status >= 100 && status <= 599 ? Integer.toString(status) : "_OTHER");
                }
                span.end();
            } finally {
                scope.close();
            }
        }
    }

    /**
     * One application operation in flight. Its outcome and failure are recorded from closed sets: an outcome word, a
     * permission name, an exception class name. An exception's message and stack trace are never recorded, because
     * they can carry an unsanitized learner id (README rule 5).
     */
    public static final class OperationSpan {
        private final Span span;
        private final Scope scope;
        private boolean ended;

        private OperationSpan(Span span, Scope scope) {
            this.span = span;
            this.scope = scope;
        }

        /** Ends the span with {@code outcome} (a result status name or another fixed word). */
        public void succeeded(String outcome) {
            end(outcome, null, null);
        }

        /** Ends the span as {@code DENIED}, naming the permission that would have allowed the operation. */
        public void denied(String missingPermission) {
            end("DENIED", missingPermission, null);
        }

        /** Ends the span as failed with {@code outcome}; records only the class name of {@code failure}. */
        public void failed(String outcome, Throwable failure) {
            end(outcome, null, failure);
        }

        private void end(String outcome, String missingPermission, Throwable failure) {
            if (ended) {
                return;
            }
            ended = true;
            try {
                span.setAttribute(OUTCOME, outcome);
                if (missingPermission != null) {
                    span.setAttribute(MISSING_PERMISSION, missingPermission);
                }
                if (failure != null) {
                    span.setAttribute(ERROR_TYPE, failure.getClass().getName());
                    span.setStatus(StatusCode.ERROR);
                }
                span.end();
            } finally {
                scope.close();
            }
        }
    }
}
