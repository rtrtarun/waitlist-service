package com.assessment.waitlist.logging;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

import com.assessment.waitlist.observability.TestTelemetry;
import com.fasterxml.jackson.databind.JsonNode;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.context.Scope;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/** H2-03: a JSON line carries trace_id and span_id exactly when a valid span is current on the logging thread. */
class JsonLogFormatterTraceTest {
    private final JsonLogFormatter formatter = new JsonLogFormatter();
    private final TestTelemetry t = new TestTelemetry();

    @AfterEach
    void close() {
        t.close();
    }

    private JsonNode format() throws Exception {
        LogRecord r = new LogRecord(Level.INFO, "hello");
        r.setLoggerName("test.Logger");
        return JsonLogFormatterTest.parseOneLine(formatter.format(r));
    }

    @Test
    void insideASpanTheLineCarriesItsIds() throws Exception {
        Span span = t.sdk.getTracer("test").spanBuilder("op").startSpan();
        try (Scope ignored = span.makeCurrent()) {
            JsonNode n = format();
            assertEquals(span.getSpanContext().getTraceId(), n.get("trace_id").asText());
            assertEquals(span.getSpanContext().getSpanId(), n.get("span_id").asText());
            assertEquals("hello", n.get("message").asText());
        } finally {
            span.end();
        }
    }

    @Test
    void outsideASpanOrAfterItsScopeTheLineHasNoIds() throws Exception {
        JsonNode before = format();
        assertFalse(before.has("trace_id") || before.has("span_id"));
        Span span = t.sdk.getTracer("test").spanBuilder("op").startSpan();
        try (Scope ignored = span.makeCurrent()) {
            format();
        } finally {
            span.end();
        }
        JsonNode after = format();
        assertFalse(after.has("trace_id") || after.has("span_id"));
    }

    @Test
    void anInvalidSpanAddsNoIds() throws Exception {
        try (Scope ignored = Span.getInvalid().makeCurrent()) {
            JsonNode n = format();
            assertFalse(n.has("trace_id") || n.has("span_id"));
        }
    }
}
