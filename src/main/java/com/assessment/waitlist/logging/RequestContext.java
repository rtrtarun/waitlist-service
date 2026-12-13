package com.assessment.waitlist.logging;

import java.util.Objects;

/**
 * The request being served by the current thread, so every log line written while it runs (the access line, the
 * {@code SecuredWaitlistService} decision lines, an unhandled-error line) carries the same {@code requestId} and, once
 * the caller is authenticated, the {@code subject}, without any class passing them around.
 *
 * <p>The HTTP server handles one request per (virtual) thread, so a thread-local is exact: {@link #open} on entry,
 * {@link #close} in a {@code finally}. {@link JsonLogFormatter} reads it on the logging thread, which is the calling
 * thread because the log handler is synchronous.
 *
 * <p>The subject stored here is written to logs as is: the caller must pass it through the shared log sanitizer first
 * (security-design 8). The request id is either a value matching {@link RequestIds#SAFE} or a generated UUID.
 */
public final class RequestContext implements AutoCloseable {
    private static final ThreadLocal<RequestContext> CURRENT = new ThreadLocal<>();

    private final String requestId;
    private final RequestContext previous;
    private volatile String subject;

    private RequestContext(String requestId, RequestContext previous) {
        this.requestId = requestId;
        this.previous = previous;
    }

    /** Makes {@code requestId} the current request of this thread until the returned context is closed. */
    public static RequestContext open(String requestId) {
        Objects.requireNonNull(requestId, "requestId must not be null");
        RequestContext context = new RequestContext(requestId, CURRENT.get());
        CURRENT.set(context);
        return context;
    }

    /** The request id of this thread's request, or null outside a request. */
    public static String currentRequestId() {
        RequestContext c = CURRENT.get();
        return c == null ? null : c.requestId;
    }

    /** The already-sanitized subject of this thread's request, or null when unknown. */
    public static String currentSubject() {
        RequestContext c = CURRENT.get();
        return c == null ? null : c.subject;
    }

    /** Records the already-sanitized subject of the authenticated caller; does nothing outside a request. */
    public static void setCurrentSubject(String sanitizedSubject) {
        RequestContext c = CURRENT.get();
        if (c != null) {
            c.subject = sanitizedSubject;
        }
    }

    @Override
    public void close() {
        if (previous == null) {
            CURRENT.remove();
        } else {
            CURRENT.set(previous);
        }
    }
}
