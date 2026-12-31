package com.assessment.waitlist.http;

import com.assessment.waitlist.api.StoreReadiness;
import com.assessment.waitlist.logging.LogFields;
import com.assessment.waitlist.logging.RequestContext;
import com.assessment.waitlist.logging.RequestIds;
import com.assessment.waitlist.model.CapacityResult;
import com.assessment.waitlist.model.CapacityStatus;
import com.assessment.waitlist.model.DropResult;
import com.assessment.waitlist.model.EnrollResult;
import com.assessment.waitlist.model.IdempotencyContext;
import com.assessment.waitlist.model.IdempotentOutcome;
import com.assessment.waitlist.model.StoredResponse;
import com.assessment.waitlist.model.RegistrationState;
import com.assessment.waitlist.model.RegistrationStatus;
import com.assessment.waitlist.model.WaitlistPage;
import com.assessment.waitlist.model.WaitlistPageStatus;
import com.assessment.waitlist.observability.Telemetry;
import com.assessment.waitlist.security.AccessDeniedException;
import com.assessment.waitlist.security.AuthenticationException;
import com.assessment.waitlist.security.InvalidIdempotencyKeyException;
import com.assessment.waitlist.security.LogSanitizer;
import com.assessment.waitlist.security.Principal;
import com.assessment.waitlist.security.SecuredWaitlistService;
import com.assessment.waitlist.security.TokenVerifier;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Consumer;

/**
 * HTTP adapter over {@link SecuredWaitlistService}, built on the JDK's built-in server (no dependencies).
 * Contains no business or policy logic: it authenticates the bearer token (security-design 4.1, 5.5), calls exactly
 * one secured service method, and maps the result to HTTP.
 * The contract is published at GET /v1/openapi.yaml.
 */
public final class WaitlistHttpServer {
    private static final System.Logger LOG = System.getLogger(WaitlistHttpServer.class.getName());
    private static final String JSON = "application/json; charset=utf-8";
    private static final String PROBLEM_JSON = "application/problem+json; charset=utf-8";
    private static final int MAX_BODY_BYTES = 8192;

    private static final String BEARER_PREFIX = "Bearer ";

    private static final String IDEMPOTENCY_KEY = "Idempotency-Key";
    /** Fixed text: never the offending value (rule 5). */
    static final String INVALID_KEY_DETAIL =
            "Invalid Idempotency-Key: send one header of 1 to 255 visible ASCII characters.";
    static final String KEY_REUSED_DETAIL = "This Idempotency-Key was already used with a different request.";

    private final TokenVerifier verifier;
    private final SecuredWaitlistService secured;
    private final HttpServer server;
    private final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();

    private final StoreReadiness readiness;
    private final Telemetry telemetry;

    /** A store that is always ready (state in this process, or a test that does not exercise readiness). */
    public WaitlistHttpServer(TokenVerifier verifier, SecuredWaitlistService secured,
                              InetSocketAddress address) throws IOException {
        this(verifier, secured, () -> true, address);
    }

    /** Records telemetry into {@link Telemetry#global()}: the OpenTelemetry agent's SDK if attached, else a no-op. */
    public WaitlistHttpServer(TokenVerifier verifier, SecuredWaitlistService secured, StoreReadiness readiness,
                              InetSocketAddress address) throws IOException {
        this(verifier, secured, readiness, address, Telemetry.global());
    }

    public WaitlistHttpServer(TokenVerifier verifier, SecuredWaitlistService secured, StoreReadiness readiness,
                              InetSocketAddress address, Telemetry telemetry) throws IOException {
        this.verifier = Objects.requireNonNull(verifier);
        this.secured = Objects.requireNonNull(secured);
        this.readiness = Objects.requireNonNull(readiness);
        this.telemetry = Objects.requireNonNull(telemetry);
        this.server = HttpServer.create(address, 0);
        this.server.createContext("/", this::handle);
        this.server.setExecutor(executor);
    }

    public void start() {
        server.start();
    }

    public void stop() {
        server.stop(0);
        executor.shutdownNow();
    }

    public int port() {
        return server.getAddress().getPort();
    }

    private void handle(HttpExchange ex) throws IOException {
        long startNanos = System.nanoTime();
        // Request id: the caller's X-Request-Id only if it has the safe shape, else a new UUID. Set before anything can
        // answer, so every response this handler writes (2xx to 5xx, public routes included) echoes it.
        String requestId = RequestIds.resolve(ex.getRequestHeaders().get(RequestIds.HEADER));
        ex.getResponseHeaders().set(RequestIds.HEADER, requestId);
        // The request's SERVER span (H2-03) is current while it is served, so every log line carries its trace id. Its
        // name and attributes come from the same fixed sets as the access line.
        try (RequestContext ignored = RequestContext.open(requestId);
             Telemetry.ServerRequest span = telemetry.startServerRequest(safeMethod(ex.getRequestMethod()),
                     Route.of(ex.getRequestURI().getRawPath()).template, ex.getRequestHeaders())) {
            Route route = Route.UNMATCHED;
            // The exchange is closed only after the response (or the 500) has been sent.
            try {
                route = Route.of(ex.getRequestURI().getRawPath());
                byte[] body;
                try (InputStream in = ex.getRequestBody()) {
                    body = in.readNBytes(MAX_BODY_BYTES); // only hashed for Idempotency-Key; bound what we read
                }
                route(ex, route, body);
            } catch (RuntimeException e) {
                // Class name only: messages and stack traces can carry raw ids (rule 5).
                LOG.log(System.Logger.Level.ERROR, "Unhandled error serving request: {0}", e.getClass().getName());
                internalError(ex);
            } finally {
                try {
                    span.setStatus(ex.getResponseCode());
                    logAccess(ex, route, startNanos);
                } finally {
                    ex.close();
                }
            }
        }
    }

    /**
     * The one access line per request. Writes only values from fixed sets: an allow-listed method name, the route
     * template (never the raw path, which can hold a learner id), the status and the duration. The request id and the
     * subject (when authenticated, already sanitized) are added by the log formatter from the request context. No
     * header, token or body ever reaches it. Successful liveness and readiness probes are DEBUG (an orchestrator
     * calls them every few seconds); every other request, and a failed probe, is INFO.
     */
    private static void logAccess(HttpExchange ex, Route route, long startNanos) {
        int status = Math.max(ex.getResponseCode(), 0); // 0: nothing was sent (the connection failed first)
        long millis = (System.nanoTime() - startNanos) / 1_000_000L;
        boolean probe = (route == Route.HEALTH || route == Route.READY) && status >= 200 && status < 300;
        LOG.log(probe ? System.Logger.Level.DEBUG : System.Logger.Level.INFO, "access", LogFields.of(
                "method", safeMethod(ex.getRequestMethod()),
                "route", route.template,
                "status", status,
                "durationMs", millis));
    }

    private static final Set<String> KNOWN_METHODS =
            Set.of("GET", "PUT", "DELETE", "POST", "HEAD", "OPTIONS", "PATCH", "TRACE", "CONNECT");

    /** The method if it is a standard one, else {@code OTHER}: the method token is caller-controlled. */
    private static String safeMethod(String method) {
        return method != null && KNOWN_METHODS.contains(method) ? method : "OTHER";
    }

    private void internalError(HttpExchange ex) throws IOException {
        if (ex.getResponseCode() != -1) {
            return; // headers already sent; nothing more can be written
        }
        problem(ex, 500, "Internal Server Error", "INTERNAL_ERROR", "Unexpected server error.");
    }

    /** The known routes with their template (the only path text the access log may carry) and allowed methods. */
    private enum Route {
        HEALTH("/v1/health", "GET"),
        READY("/v1/health/ready", "GET"),
        CONTRACT("/v1/openapi.yaml", "GET"),
        OFFERING("/v1/offering", "GET"),
        WAITLIST("/v1/offering/waitlist", "GET"),
        SUMMARY("/v1/offering/summary", "GET"),
        ENROLLMENT("/v1/offering/enrollments/{learnerId}", "GET, PUT, DELETE"),
        LEARNER("/v1/learners/{learnerId}", "PUT"),
        PROMOTIONS("/v1/offering/promotions", "POST"),
        CAPACITY("/v1/offering/capacity", "PUT"),
        /** No route matches: logged under this fixed word, never the raw path. */
        UNMATCHED("unmatched", null);

        final String template;
        final String allowed;

        Route(String template, String allowed) {
            this.template = template;
            this.allowed = allowed;
        }

        static Route of(String rawPath) {
            String[] seg = rawPath.split("/", -1); // ["", "v1", ...]
            if (seg.length >= 3 && seg[1].equals("v1")) {
                String resource = seg[2];
                if (seg.length == 3 && resource.equals("health")) {
                    return HEALTH;
                } else if (seg.length == 4 && resource.equals("health") && seg[3].equals("ready")) {
                    return READY;
                } else if (seg.length == 3 && resource.equals("openapi.yaml")) {
                    return CONTRACT;
                } else if (seg.length == 3 && resource.equals("offering")) {
                    return OFFERING;
                } else if (seg.length == 4 && resource.equals("offering") && seg[3].equals("waitlist")) {
                    return WAITLIST;
                } else if (seg.length == 4 && resource.equals("offering") && seg[3].equals("summary")) {
                    return SUMMARY;
                } else if (seg.length == 4 && resource.equals("offering") && seg[3].equals("promotions")) {
                    return PROMOTIONS;
                } else if (seg.length == 4 && resource.equals("offering") && seg[3].equals("capacity")) {
                    return CAPACITY;
                } else if (seg.length == 5 && resource.equals("offering") && seg[3].equals("enrollments")) {
                    return ENROLLMENT;
                } else if (seg.length == 4 && resource.equals("learners")) {
                    return LEARNER;
                }
            }
            return UNMATCHED;
        }
    }

    /** Security-design 5.5: steps 1 (route, 404), 2 (public allow-list), 3 (authenticate), 4 (method, 405), 5 (one call). */
    private void route(HttpExchange ex, Route route, byte[] body) throws IOException {
        String method = ex.getRequestMethod();
        String[] seg = ex.getRequestURI().getRawPath().split("/", -1); // ["", "v1", ...]
        String allowed = route.allowed;
        if (route == Route.UNMATCHED) {
            notFound(ex); // step 1: no authentication needed to learn that a path does not exist
            return;
        }
        String learnerId = null;
        if (route == Route.ENROLLMENT || route == Route.LEARNER) {
            try {
                learnerId = decode(seg[seg.length - 1]);
            } catch (IllegalArgumentException e) {
                // Not expected (the JDK server rejects bad escapes); syntax-only, same for every caller (5.5).
                problem(ex, 400, "Bad Request", "BAD_REQUEST", "Malformed request path.");
                return;
            }
        }
        // Step 2: the public allow-list is exactly (GET, /v1/health), (GET, /v1/health/ready) and
        // (GET, /v1/openapi.yaml) (security-design 5.4, 5.5). Any other method on these paths stays protected.
        if (method.equals("GET") && route == Route.HEALTH) {
            send(ex, 200, "{\"status\":\"UP\"}");
            return;
        }
        if (method.equals("GET") && route == Route.READY) { // orchestrator probes carry no token
            sendReadiness(ex);
            return;
        }
        if (method.equals("GET") && route == Route.CONTRACT) {
            sendContract(ex);
            return;
        }
        Principal principal = authenticate(ex); // step 3
        if (principal == null) {
            return;
        }
        if (!allowedMethods(allowed).contains(method)) { // step 4
            methodNotAllowed(ex, allowed);
            return;
        }
        try { // step 5: exactly one SecuredWaitlistService call, then encode
            switch (route) {
                case OFFERING -> send(ex, 200, Json.snapshot(secured.snapshot(principal)));
                case WAITLIST -> sendWaitlistPage(ex, principal);
                case SUMMARY -> send(ex, 200, Json.summary(secured.summary(principal)));
                case ENROLLMENT -> {
                    if (method.equals("GET")) {
                        sendStatus(ex, principal, learnerId); // read-only: an Idempotency-Key is ignored
                    } else {
                        enrollment(ex, principal, learnerId, method.equals("PUT"), body);
                    }
                }
                case LEARNER -> putLearner(ex, principal, learnerId);
                case PROMOTIONS -> send(ex, 200, Json.promotionResult(secured.fillOpenSeats(principal)));
                case CAPACITY -> {
                    CapacityResult result = secured.changeCapacity(principal, capacity(ex.getRequestURI().getRawQuery()));
                    if (result.status() == CapacityStatus.INVALID_REQUEST) {
                        problem(ex, 400, "Bad Request", "BAD_REQUEST", CapacityResult.RANGE_RULE);
                    } else {
                        send(ex, HttpStatusMapper.forCapacity(result.status()), Json.capacityResult(result));
                    }
                }
                default -> throw new IllegalStateException("unreachable route");
            }
        } catch (AccessDeniedException e) {
            // Fixed text; the missing permission was already logged by SecuredWaitlistService.
            problem(ex, 403, "Forbidden", "FORBIDDEN", "You are not allowed to perform this operation.");
        }
    }

    /** PUT enrolls, DELETE drops; with an Idempotency-Key the stored response of the same request is replayed. */
    private void enrollment(HttpExchange ex, Principal principal, String learnerId, boolean enroll, byte[] body)
            throws IOException {
        List<String> keys = ex.getRequestHeaders().get(IDEMPOTENCY_KEY);
        if (keys == null || keys.isEmpty()) {
            if (enroll) {
                var result = secured.enroll(principal, learnerId);
                telemetry.recordEnroll(result);
                send(ex, HttpStatusMapper.forEnroll(result.status()), Json.enrollResult(result));
            } else {
                var result = secured.drop(principal, learnerId);
                telemetry.recordDrop(result);
                send(ex, HttpStatusMapper.forDrop(result.status()), Json.dropResult(result));
            }
            return;
        }
        String requestHash = requestHash(ex.getRequestURI().getRawQuery(), body);
        try { // the secured service checks the permission before it looks at the keys
            if (enroll) {
                sendOutcome(ex, secured.enroll(principal, learnerId, keys, requestHash, WaitlistHttpServer::stored),
                        telemetry::recordEnroll);
            } else {
                sendOutcome(ex, secured.drop(principal, learnerId, keys, requestHash, WaitlistHttpServer::stored),
                        telemetry::recordDrop);
            }
        } catch (InvalidIdempotencyKeyException e) {
            problem(ex, 400, "Bad Request", "BAD_REQUEST", INVALID_KEY_DETAIL);
        }
    }

    /**
     * What of the request is not already in the scope (method, learnerId): the query string and the body (its first
     * {@value #MAX_BODY_BYTES} bytes). Neither is used by the operation, but a different one is a different request.
     */
    private static String requestHash(String rawQuery, byte[] body) {
        return IdempotencyContext.digest(rawQuery == null ? "" : rawQuery,
                new String(body, StandardCharsets.ISO_8859_1)); // one char per byte: nothing is lost
    }

    private static StoredResponse stored(EnrollResult result) {
        return new StoredResponse(HttpStatusMapper.forEnroll(result.status()), Json.enrollResult(result));
    }

    private static StoredResponse stored(DropResult result) {
        return new StoredResponse(HttpStatusMapper.forDrop(result.status()), Json.dropResult(result));
    }

    /** Counts only what ran now: a replay changed nothing. */
    private <R> void sendOutcome(HttpExchange ex, IdempotentOutcome<R> outcome, Consumer<R> record)
            throws IOException {
        switch (outcome) {
            case IdempotentOutcome.Executed<R> executed -> {
                record.accept(executed.result());
                send(ex, executed.response().status(), executed.response().body());
            }
            case IdempotentOutcome.Replayed<R> replayed ->
                    send(ex, replayed.response().status(), replayed.response().body());
            case IdempotentOutcome.KeyReused<R>() ->
                    problem(ex, 422, "Unprocessable Content", "IDEMPOTENCY_KEY_REUSED", KEY_REUSED_DETAIL);
        }
    }

    private static List<String> allowedMethods(String allowed) {
        return List.of(allowed.split(", "));
    }

    /**
     * Security-design 4.1. Returns the principal, or null after writing the 401. The reason a token was rejected is
     * logged at DEBUG (sanitized, never the token) and never sent to the client.
     */
    private Principal authenticate(HttpExchange ex) throws IOException {
        List<String> headers = ex.getRequestHeaders().get("Authorization");
        if (headers == null || headers.isEmpty()) {
            return unauthorized(ex, false);
        }
        if (headers.size() > 1) {
            return unauthorized(ex, true); // never read only the first of several headers
        }
        String value = headers.get(0);
        if (value == null || value.length() < BEARER_PREFIX.length()
                || !value.regionMatches(true, 0, BEARER_PREFIX, 0, BEARER_PREFIX.length())) {
            return unauthorized(ex, false);
        }
        String token = value.substring(BEARER_PREFIX.length());
        if (token.isEmpty() || token.charAt(0) == ' ') { // non-empty token after a single space
            return unauthorized(ex, true);
        }
        try {
            Principal principal = verifier.verify(token);
            if (principal == null) {
                return unauthorized(ex, true);
            }
            // The subject is caller-influenced (it comes from the token): the shared sanitizer, then the log context.
            RequestContext.setCurrentSubject(LogSanitizer.sanitize(principal.subject()));
            return principal;
        } catch (AuthenticationException e) {
            LOG.log(System.Logger.Level.DEBUG, "token rejected: {0}", LogSanitizer.sanitize(e.getMessage()));
            return unauthorized(ex, true);
        }
    }

    private Principal unauthorized(HttpExchange ex, boolean invalidToken) throws IOException {
        ex.getResponseHeaders().set("WWW-Authenticate",
                invalidToken ? "Bearer realm=\"waitlist\", error=\"invalid_token\"" : "Bearer realm=\"waitlist\"");
        problem(ex, 401, "Unauthorized", "UNAUTHORIZED", "Missing or invalid bearer token.");
        return null;
    }

    private void putLearner(HttpExchange ex, Principal principal, String learnerId) throws IOException {
        Set<String> courses;
        try {
            courses = completedCourses(ex.getRequestURI().getRawQuery());
        } catch (IllegalArgumentException e) {
            // fixed text: the decoder's own message would echo the offending input
            problem(ex, 400, "Bad Request", "BAD_REQUEST", "Malformed query string.");
            return;
        }
        try {
            var learner = secured.putLearner(principal, learnerId, courses);
            send(ex, 200, Json.learner(learner));
        } catch (IllegalArgumentException e) {
            // reached only after the permission check passed (a denial is an AccessDeniedException)
            problem(ex, 400, "Bad Request", "BAD_REQUEST", e.getMessage());
        }
    }

    /**
     * The decoded {@code completedCourses} values of a raw query string (comma-separated, empty items dropped).
     *
     * @throws IllegalArgumentException if a percent escape cannot be decoded (the message may echo input: do not send it)
     */
    static Set<String> completedCourses(String rawQuery) {
        Set<String> courses = new HashSet<>();
        if (rawQuery != null) {
            for (String pair : rawQuery.split("&")) {
                int eq = pair.indexOf('=');
                String key = decode(eq < 0 ? pair : pair.substring(0, eq));
                if (key.equals("completedCourses") && eq >= 0) {
                    for (String course : decode(pair.substring(eq + 1)).split(",")) {
                        if (!course.isEmpty()) {
                            courses.add(course);
                        }
                    }
                }
            }
        }
        return courses;
    }

    /** The caller's own standing (security-design 13): 200 for every state, NOT_PRESENT included; 400 for a bad id. */
    private void sendStatus(HttpExchange ex, Principal principal, String learnerId) throws IOException {
        RegistrationStatus status = secured.status(principal, learnerId);
        send(ex, status.state() == RegistrationState.INVALID_REQUEST ? 400 : 200, Json.registrationStatus(status));
    }

    /** Page size when the request has no {@code limit} (openapi.yaml). The range check is the domain's. */
    static final int DEFAULT_PAGE_LIMIT = 50;

    /** Written in place of a paging value that is not a plain number or is repeated; the domain rejects it. */
    private static final int INVALID_PAGING_VALUE = -1;

    /** Fixed text: never the offending value (rule 5). */
    static final String INVALID_PAGING_DETAIL = "Invalid paging parameters: after must be an integer of 0 or more"
            + " and limit an integer from 1 to " + WaitlistPage.MAX_LIMIT + ", each given at most once.";

    /** The parsed {@code after} and {@code limit} of a waitlist request; either may be {@link #INVALID_PAGING_VALUE}. */
    record Paging(long after, int limit) {
    }

    /**
     * One call: the secured service checks the permission first (a learner gets 403 whatever the parameters), then the
     * domain checks the range. A bad value is never echoed: the 400 detail is fixed text.
     */
    private void sendWaitlistPage(HttpExchange ex, Principal principal) throws IOException {
        Paging paging = paging(ex.getRequestURI().getRawQuery());
        WaitlistPage page = secured.waitlistPage(principal, paging.after(), paging.limit());
        if (page.status() == WaitlistPageStatus.INVALID_REQUEST) {
            problem(ex, 400, "Bad Request", "BAD_REQUEST", INVALID_PAGING_DETAIL);
        } else {
            send(ex, 200, Json.waitlistPage(page));
        }
    }

    /**
     * Parses {@code after} (default 0, the head) and {@code limit} (default {@link #DEFAULT_PAGE_LIMIT}) from a raw
     * query string. Names and values are percent-decoded and names are case-sensitive; other parameters are ignored.
     * A value that is not 1 to 19 ASCII digits fitting a long, or a parameter given more than once (after decoding),
     * becomes {@link #INVALID_PAGING_VALUE}, so the request fails the domain's range check after the permission check,
     * like an out-of-range number. This is syntax only: the range itself is the domain's.
     */
    static Paging paging(String rawQuery) {
        long after = 0;
        long limit = DEFAULT_PAGE_LIMIT;
        boolean seenAfter = false;
        boolean seenLimit = false;
        if (rawQuery != null) {
            for (String pair : rawQuery.split("&")) {
                int eq = pair.indexOf('=');
                String name;
                String value;
                try {
                    name = decode(eq < 0 ? pair : pair.substring(0, eq));
                    value = eq < 0 ? "" : decode(pair.substring(eq + 1));
                } catch (IllegalArgumentException e) {
                    // Not expected (the JDK server rejects bad escapes): an undecodable name could be either parameter.
                    return new Paging(INVALID_PAGING_VALUE, INVALID_PAGING_VALUE);
                }
                if (name.equals("after")) {
                    after = seenAfter ? INVALID_PAGING_VALUE : digits(value);
                    seenAfter = true;
                } else if (name.equals("limit")) {
                    limit = seenLimit ? INVALID_PAGING_VALUE : digits(value);
                    seenLimit = true;
                }
            }
        }
        int limitValue = (limit < 0 || limit > Integer.MAX_VALUE) ? INVALID_PAGING_VALUE : (int) limit;
        return new Paging(after, limitValue);
    }

    /** The value of 1 to 19 ASCII digits if it fits a long, else {@link #INVALID_PAGING_VALUE}. No sign, space or other digits. */
    private static long digits(String value) {
        if (value.isEmpty() || value.length() > 19) {
            return INVALID_PAGING_VALUE;
        }
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c < '0' || c > '9') { // Long.parseLong alone would also accept a sign and non-ASCII digits
                return INVALID_PAGING_VALUE;
            }
        }
        try {
            return Long.parseLong(value);
        } catch (NumberFormatException e) {
            return INVALID_PAGING_VALUE; // 19 digits above Long.MAX_VALUE
        }
    }

    private void methodNotAllowed(HttpExchange ex, String allowed) throws IOException {
        ex.getResponseHeaders().set("Allow", allowed);
        problem(ex, 405, "Method Not Allowed", "METHOD_NOT_ALLOWED", "Allowed: " + allowed);
    }

    private void notFound(HttpExchange ex) throws IOException {
        problem(ex, 404, "Not Found", "NOT_FOUND", "No such resource.");
    }

    /** 200 when the store answers its trivial query in time, else 503 with fixed text (never the store's own error). */
    private void sendReadiness(HttpExchange ex) throws IOException {
        boolean ready;
        try {
            ready = readiness.isReady();
        } catch (RuntimeException e) {
            ready = false; // the check must not throw; if it does, the store is not ready and nothing is leaked
        }
        if (ready) {
            send(ex, 200, "{\"status\":\"READY\"}");
        } else {
            problem(ex, 503, "Service Unavailable", "SERVICE_UNAVAILABLE", "The service is not ready to serve requests.");
        }
    }

    private void sendContract(HttpExchange ex) throws IOException {
        try (InputStream in = WaitlistHttpServer.class.getResourceAsStream("/openapi/openapi.yaml")) {
            if (in == null) {
                internalError(ex);
                return;
            }
            byte[] body = in.readAllBytes();
            ex.getResponseHeaders().set("Content-Type", "application/yaml; charset=utf-8");
            ex.sendResponseHeaders(200, body.length);
            ex.getResponseBody().write(body);
        }
    }

    private void send(HttpExchange ex, int status, String json) throws IOException {
        write(ex, status, JSON, json);
    }

    private void problem(HttpExchange ex, int status, String title, String code, String detail) throws IOException {
        write(ex, status, PROBLEM_JSON, Json.problem(status, title, code, detail));
    }

    private void write(HttpExchange ex, int status, String contentType, String json) throws IOException {
        byte[] body = json.getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().set("Content-Type", contentType);
        ex.sendResponseHeaders(status, body.length);
        ex.getResponseBody().write(body);
    }

    /** Written in place of a capacity that is missing, not a plain number or repeated; the domain rejects it. */
    private static final int INVALID_CAPACITY_VALUE = -1;

    /**
     * Parses {@code capacity} from a raw query string: 1 to 6 ASCII digits, given once. Anything else becomes
     * {@link #INVALID_CAPACITY_VALUE}, so the request fails the domain's range check after the permission check. This
     * is syntax only: the range itself is the domain's.
     */
    static int capacity(String rawQuery) {
        String value = null;
        if (rawQuery != null) {
            for (String pair : rawQuery.split("&")) {
                int eq = pair.indexOf('=');
                String key;
                try {
                    key = decode(eq < 0 ? pair : pair.substring(0, eq));
                } catch (IllegalArgumentException e) {
                    return INVALID_CAPACITY_VALUE;
                }
                if (key.equals("capacity")) {
                    if (value != null || eq < 0) {
                        return INVALID_CAPACITY_VALUE;
                    }
                    value = pair.substring(eq + 1);
                }
            }
        }
        if (value == null || !value.matches("[0-9]{1,6}")) {
            return INVALID_CAPACITY_VALUE;
        }
        int result = 0;
        for (int i = 0; i < value.length(); i++) {
            result = result * 10 + (value.charAt(i) - '0'); // at most 6 ASCII digits, so no overflow
        }
        return result;
    }

    /** Percent-decodes a raw URL component; '+' is kept literal (path semantics). */
    static String decode(String raw) {
        return URLDecoder.decode(raw.replace("+", "%2B"), StandardCharsets.UTF_8);
    }

    static List<String> supportedRoutes() {
        return List.of("GET /v1/health", "GET /v1/health/ready", "GET /v1/openapi.yaml", "GET /v1/offering",
                "GET /v1/offering/waitlist", "GET /v1/offering/summary",
                "GET /v1/offering/enrollments/{learnerId}", "PUT /v1/offering/enrollments/{learnerId}", "DELETE /v1/offering/enrollments/{learnerId}",
                "PUT /v1/learners/{learnerId}", "POST /v1/offering/promotions", "PUT /v1/offering/capacity");
    }
}
