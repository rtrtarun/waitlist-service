package com.assessment.waitlist.logging;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Instant;
import java.util.List;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import org.junit.jupiter.api.Test;

/** H2-05: every record becomes exactly one valid JSON object, whatever the message, subject or fields contain. */
class JsonLogFormatterTest {
    private static final ObjectMapper JSON = new ObjectMapper().enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
    private static final String HOSTILE = "a\"b\\c\nd\re\tf\u0000g\u001bh\u0085i\u2028j\u2029k\u202El\u200Bm\uD800n\uD83D\uDE00o";

    private final JsonLogFormatter formatter = new JsonLogFormatter();

    private static LogRecord record(Level level, String message, Object... params) {
        LogRecord r = new LogRecord(level, message);
        r.setLoggerName("test.Logger");
        if (params.length > 0) {
            r.setParameters(params);
        }
        return r;
    }

    /** Asserts one line (a single trailing line feed, no other line break of any kind) and returns it parsed. */
    static JsonNode parseOneLine(String formatted) throws Exception {
        assertTrue(formatted.endsWith("}\n"), formatted);
        String line = formatted.substring(0, formatted.length() - 1);
        for (char c : line.toCharArray()) {
            assertFalse(c == '\n' || c == '\r' || c == '\u0085' || c == '\u2028' || c == '\u2029' || c < 0x20,
                    "raw line break or control character in: " + line);
        }
        JsonNode node = JSON.readTree(line);
        assertTrue(node.isObject(), line);
        return node;
    }

    @Test
    void standardFieldsAreTimeLevelLoggerAndMessage() throws Exception {
        LogRecord r = record(Level.INFO, "hello");
        r.setInstant(Instant.parse("2026-12-13T10:15:30.123456Z"));
        JsonNode n = parseOneLine(formatter.format(r));
        assertEquals("2026-12-13T10:15:30.123456Z", n.get("time").asText());
        assertEquals("INFO", n.get("level").asText());
        assertEquals("test.Logger", n.get("logger").asText());
        assertEquals("hello", n.get("message").asText());
        assertFalse(n.has("requestId"));
        assertFalse(n.has("subject"));
    }

    @Test
    void timeIsIso8601UtcForTheCurrentInstant() throws Exception {
        JsonNode n = parseOneLine(formatter.format(record(Level.INFO, "x")));
        String time = n.get("time").asText();
        assertTrue(time.endsWith("Z"), time);
        Instant.parse(time);
    }

    @Test
    void levelsUseTheSystemLoggerNames() {
        assertEquals("ERROR", JsonLogFormatter.levelName(Level.SEVERE));
        assertEquals("WARNING", JsonLogFormatter.levelName(Level.WARNING));
        assertEquals("INFO", JsonLogFormatter.levelName(Level.INFO));
        assertEquals("DEBUG", JsonLogFormatter.levelName(Level.FINE));
        assertEquals("TRACE", JsonLogFormatter.levelName(Level.FINEST));
    }

    @Test
    void hostileMessageStaysOneValidLineAndRoundTrips() throws Exception {
        JsonNode n = parseOneLine(formatter.format(record(Level.INFO, HOSTILE)));
        assertEquals(HOSTILE, n.get("message").asText());
    }

    @Test
    void hostileParameterIsAValueNotAPattern() throws Exception {
        JsonNode n = parseOneLine(formatter.format(record(Level.SEVERE, "failed: {0}", HOSTILE + "{1}{0}")));
        assertEquals("failed: " + HOSTILE + "{1}{0}", n.get("message").asText());
    }

    @Test
    void hostileLoggerNameAndNullMessageStillGiveValidJson() throws Exception {
        LogRecord r = new LogRecord(Level.INFO, null);
        r.setLoggerName(HOSTILE);
        JsonNode n = parseOneLine(formatter.format(r));
        assertEquals(HOSTILE, n.get("logger").asText());
        assertEquals("", n.get("message").asText());
        r.setLoggerName(null);
        assertEquals("", parseOneLine(formatter.format(r)).get("logger").asText());
    }

    @Test
    void requestIdAndSubjectComeFromTheRequestContextOfTheCallingThread() throws Exception {
        try (RequestContext ignored = RequestContext.open("req-1.a_b")) {
            RequestContext.setCurrentSubject("who");
            JsonNode n = parseOneLine(formatter.format(record(Level.INFO, "m")));
            assertEquals("req-1.a_b", n.get("requestId").asText());
            assertEquals("who", n.get("subject").asText());
        }
        JsonNode after = parseOneLine(formatter.format(record(Level.INFO, "m")));
        assertFalse(after.has("requestId"));
        assertFalse(after.has("subject"));
    }

    @Test
    void hostileSubjectIsEscapedIntoOneValidLine() throws Exception {
        try (RequestContext ignored = RequestContext.open("r")) {
            RequestContext.setCurrentSubject("evil\"\nname\r\n{\"level\":\"ERROR\"}");
            String line = formatter.format(record(Level.INFO, "m"));
            JsonNode n = parseOneLine(line);
            assertEquals("evil\"\nname\r\n{\"level\":\"ERROR\"}", n.get("subject").asText());
            assertEquals("INFO", n.get("level").asText(), "an injected member must not override a real one");
        }
    }

    @Test
    void logFieldsBecomeTopLevelMembersInOrderWithTypes() throws Exception {
        LogFields fields = LogFields.of("method", "GET", "status", 200, "durationMs", 12L, "ok", true, "route", HOSTILE);
        String line = formatter.format(record(Level.INFO, "access", fields));
        JsonNode n = parseOneLine(line);
        assertEquals("access", n.get("message").asText(), "the fields are not part of the message");
        assertEquals("GET", n.get("method").asText());
        assertTrue(n.get("status").isInt());
        assertEquals(200, n.get("status").asInt());
        assertEquals(12L, n.get("durationMs").asLong());
        assertTrue(n.get("ok").asBoolean());
        assertEquals(HOSTILE, n.get("route").asText());
        List<String> names = new java.util.ArrayList<>();
        n.fieldNames().forEachRemaining(names::add);
        assertEquals(List.of("time", "level", "logger", "message", "method", "status", "durationMs", "ok", "route"), names);
    }

    @Test
    void nonFiniteNumbersAndNullFieldValuesStayValidJson() throws Exception {
        LogFields fields = LogFields.of("a", Double.NaN, "b", Double.POSITIVE_INFINITY, "c", Float.NEGATIVE_INFINITY,
                "d", null, "e", 1.5d, "f", new java.math.BigDecimal("2.50"), "g", new StringBuilder("sb"));
        JsonNode n = parseOneLine(formatter.format(record(Level.INFO, "m", fields)));
        assertEquals("NaN", n.get("a").asText());
        assertTrue(n.get("a").isTextual() && n.get("b").isTextual() && n.get("c").isTextual());
        assertTrue(n.get("d").isNull());
        assertEquals(1.5d, n.get("e").asDouble());
        assertEquals(2.5d, n.get("f").asDouble());
        assertEquals("sb", n.get("g").asText());
    }

    @Test
    void logFieldsMayNotReuseAReservedNameOrBeNull() {
        for (String reserved : List.of("time", "level", "logger", "message", "requestId", "subject", "exception")) {
            org.junit.jupiter.api.Assertions.assertThrows(IllegalArgumentException.class,
                    () -> LogFields.of(reserved, "x"), reserved);
        }
        java.util.Map<String, Object> withNullKey = new java.util.HashMap<>();
        withNullKey.put(null, "x");
        org.junit.jupiter.api.Assertions.assertThrows(IllegalArgumentException.class, () -> new LogFields(withNullKey));
    }

    @Test
    void aThrowableIsRecordedByClassNameOnly() throws Exception {
        LogRecord r = record(Level.WARNING, "boom");
        r.setThrown(new IllegalStateException("secret-learner-id-42"));
        String line = formatter.format(r);
        JsonNode n = parseOneLine(line);
        assertEquals("java.lang.IllegalStateException", n.get("exception").asText());
        assertFalse(line.contains("secret-learner-id-42"));
        assertFalse(line.contains("at com.assessment") || line.contains("\tat "));
    }

    @Test
    void noRequestMeansNoRequestIdMember() throws Exception {
        assertNull(RequestContext.currentRequestId());
        assertFalse(parseOneLine(formatter.format(record(Level.INFO, "startup"))).has("requestId"));
    }
}
