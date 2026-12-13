package com.assessment.waitlist.logging;

import java.util.List;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * Request id policy: an inbound {@code X-Request-Id} is kept only when it is a single header whose value is 1 to 64
 * characters from {@code [A-Za-z0-9._-]}; anything else (absent, empty, too long, other characters, several headers)
 * is replaced by a fresh random UUID. So a request id is always safe to echo in a header and to write to a log.
 */
public final class RequestIds {
    /** The only accepted shape of a caller-supplied request id. */
    public static final Pattern SAFE = Pattern.compile("[A-Za-z0-9._-]{1,64}");
    /** The header name, on requests and on every response. */
    public static final String HEADER = "X-Request-Id";

    private RequestIds() {
    }

    /** The id to use for a request whose {@code X-Request-Id} header values are {@code inbound} (null or empty if none). */
    public static String resolve(List<String> inbound) {
        if (inbound != null && inbound.size() == 1) {
            String value = inbound.get(0);
            if (value != null && SAFE.matcher(value).matches()) {
                return value;
            }
        }
        return UUID.randomUUID().toString();
    }
}
