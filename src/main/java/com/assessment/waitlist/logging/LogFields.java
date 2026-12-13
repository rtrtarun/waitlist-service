package com.assessment.waitlist.logging;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Extra structured fields for one log line. Pass one as an argument of a {@code System.Logger} call; {@link
 * JsonLogFormatter} writes each entry as a top-level JSON member after the standard ones. Keys must be fixed names
 * chosen by the code; values are strings (escaped by the formatter, and sanitized by the caller if caller-controlled),
 * numbers or booleans.
 */
public record LogFields(Map<String, Object> values) {
    public LogFields {
        values = Collections.unmodifiableMap(new LinkedHashMap<>(values));
    }

    /** Alternating key, value pairs, in order. */
    public static LogFields of(Object... keyValues) {
        if (keyValues.length % 2 != 0) {
            throw new IllegalArgumentException("key/value pairs expected");
        }
        Map<String, Object> m = new LinkedHashMap<>();
        for (int i = 0; i < keyValues.length; i += 2) {
            m.put((String) keyValues[i], keyValues[i + 1]);
        }
        return new LogFields(m);
    }

    /** Fields are not part of the printed message. */
    @Override
    public String toString() {
        return "";
    }
}
