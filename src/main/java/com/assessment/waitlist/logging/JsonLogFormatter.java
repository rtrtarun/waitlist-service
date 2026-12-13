package com.assessment.waitlist.logging;

import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.SpanContext;
import java.util.Map;
import java.util.logging.Formatter;
import java.util.logging.Level;
import java.util.logging.LogRecord;

/**
 * Formats a log record as exactly one JSON object on one line: {@code time} (ISO-8601 UTC), {@code level},
 * {@code logger}, {@code message}, then {@code requestId} and {@code subject} when {@link RequestContext} knows them,
 * then {@code trace_id} and {@code span_id} (OpenTelemetry, lower-case hex) when a span is current on the logging
 * thread, then the members of any {@link LogFields} argument, then {@code exception} (the class name only) when a
 * throwable was attached. A stack trace or exception message is never written (README rule 5).
 *
 * <p>Every string is escaped so the output is valid JSON whatever it contains and can never span two lines: quote,
 * backslash, every control character, the Unicode line and paragraph separators, format characters and unpaired
 * surrogates are written as escapes. The output ends with a single line feed, the record separator.
 *
 * <p>The request context is read on the calling thread, so the handler that uses this must be synchronous.
 */
public final class JsonLogFormatter extends Formatter {
    private static final String HEX = "0123456789abcdef";

    @Override
    public String format(LogRecord record) {
        StringBuilder out = new StringBuilder(256);
        out.append("{\"time\":");
        string(out, record.getInstant().toString());
        out.append(",\"level\":");
        string(out, levelName(record.getLevel()));
        out.append(",\"logger\":");
        string(out, record.getLoggerName() == null ? "" : record.getLoggerName());
        out.append(",\"message\":");
        string(out, message(record));
        String requestId = RequestContext.currentRequestId();
        if (requestId != null) {
            out.append(",\"requestId\":");
            string(out, requestId);
        }
        String subject = RequestContext.currentSubject();
        if (subject != null) {
            out.append(",\"subject\":");
            string(out, subject);
        }
        SpanContext span = Span.current().getSpanContext(); // H2-03: correlates the line with its trace
        if (span.isValid()) {
            out.append(",\"trace_id\":");
            string(out, span.getTraceId());
            out.append(",\"span_id\":");
            string(out, span.getSpanId());
        }
        Object[] parameters = record.getParameters();
        if (parameters != null) {
            for (Object parameter : parameters) {
                if (parameter instanceof LogFields fields) {
                    for (Map.Entry<String, Object> e : fields.values().entrySet()) {
                        out.append(',');
                        string(out, e.getKey());
                        out.append(':');
                        value(out, e.getValue());
                    }
                }
            }
        }
        if (record.getThrown() != null) {
            out.append(",\"exception\":");
            string(out, record.getThrown().getClass().getName());
        }
        return out.append("}\n").toString();
    }

    private String message(LogRecord record) {
        try {
            String m = formatMessage(record);
            return m == null ? "" : m;
        } catch (RuntimeException e) {
            return record.getMessage() == null ? "" : record.getMessage(); // a bad MessageFormat pattern must not lose the line
        }
    }

    /** DEBUG, INFO, WARNING, ERROR (the {@code System.Logger} names) and TRACE; anything else keeps its JUL name. */
    static String levelName(Level level) {
        int v = level.intValue();
        if (v >= Level.SEVERE.intValue()) {
            return "ERROR";
        }
        if (v >= Level.WARNING.intValue()) {
            return "WARNING";
        }
        if (v >= Level.INFO.intValue()) {
            return "INFO";
        }
        if (v >= Level.FINE.intValue()) {
            return "DEBUG";
        }
        return "TRACE";
    }

    /** A JSON value: {@code null}, a boolean, a finite number or (anything else, NaN and infinities included) a string. */
    private static void value(StringBuilder out, Object value) {
        if (value == null) {
            out.append("null");
        } else if (value instanceof Boolean
                || value instanceof Integer || value instanceof Long || value instanceof Short || value instanceof Byte
                || value instanceof java.math.BigInteger || value instanceof java.math.BigDecimal
                || (value instanceof Double d && Double.isFinite(d))
                || (value instanceof Float f && Float.isFinite(f))) {
            out.append(value);
        } else {
            string(out, String.valueOf(value));
        }
    }

    /** Appends {@code s} as a JSON string literal (with its quotes). */
    static void string(StringBuilder out, String s) {
        out.append('"');
        int i = 0;
        while (i < s.length()) {
            int cp = s.codePointAt(i);
            i += Character.charCount(cp);
            switch (cp) {
                case '"' -> out.append("\\\"");
                case '\\' -> out.append("\\\\");
                case '\n' -> out.append("\\n");
                case '\r' -> out.append("\\r");
                case '\t' -> out.append("\\t");
                case '\b' -> out.append("\\b");
                case '\f' -> out.append("\\f");
                default -> {
                    if (needsEscape(cp)) {
                        for (char unit : Character.toChars(cp)) {
                            out.append("\\u")
                                    .append(HEX.charAt((unit >> 12) & 0xF)).append(HEX.charAt((unit >> 8) & 0xF))
                                    .append(HEX.charAt((unit >> 4) & 0xF)).append(HEX.charAt(unit & 0xF));
                        }
                    } else {
                        out.appendCodePoint(cp);
                    }
                }
            }
        }
        out.append('"');
    }

    private static boolean needsEscape(int cp) {
        if (Character.isISOControl(cp)) {
            return true;
        }
        int type = Character.getType(cp);
        return type == Character.LINE_SEPARATOR || type == Character.PARAGRAPH_SEPARATOR
                || type == Character.FORMAT || type == Character.SURROGATE;
    }
}
