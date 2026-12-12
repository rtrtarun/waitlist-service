package com.assessment.waitlist.http;

import com.assessment.waitlist.api.CourseOfferingService;
import com.assessment.waitlist.api.LearnerRegistry;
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

/**
 * HTTP adapter over {@link CourseOfferingService}, built on the JDK's built-in server (no dependencies).
 * Contains no business logic: it parses the request, calls the service, and maps the result to HTTP.
 * The contract is published at GET /v1/openapi.yaml.
 */
public final class WaitlistHttpServer {
    private static final System.Logger LOG = System.getLogger(WaitlistHttpServer.class.getName());
    private static final String JSON = "application/json; charset=utf-8";
    private static final String PROBLEM_JSON = "application/problem+json; charset=utf-8";
    private static final int MAX_BODY_BYTES = 8192;

    private final CourseOfferingService service;
    private final LearnerRegistry directory;
    private final HttpServer server;
    private final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();

    public WaitlistHttpServer(CourseOfferingService service, LearnerRegistry directory,
                              InetSocketAddress address) throws IOException {
        this.service = Objects.requireNonNull(service);
        this.directory = Objects.requireNonNull(directory);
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
        // The exchange is closed only after the response (or the 500) has been sent.
        try {
            try (InputStream in = ex.getRequestBody()) {
                in.readNBytes(MAX_BODY_BYTES); // bodies are not used; bound what we read
            }
            route(ex);
        } catch (RuntimeException e) {
            // Class name only: messages and stack traces can carry raw ids (rule 5).
            LOG.log(System.Logger.Level.ERROR, "Unhandled error serving request: {0}", e.getClass().getName());
            internalError(ex);
        } finally {
            ex.close();
        }
    }

    private void internalError(HttpExchange ex) throws IOException {
        if (ex.getResponseCode() != -1) {
            return; // headers already sent; nothing more can be written
        }
        problem(ex, 500, "Internal Server Error", "INTERNAL_ERROR", "Unexpected server error.");
    }

    private void route(HttpExchange ex) throws IOException {
        String method = ex.getRequestMethod();
        String[] seg = ex.getRequestURI().getRawPath().split("/", -1); // ["", "v1", ...]
        if (seg.length < 3 || !seg[1].equals("v1")) {
            notFound(ex);
            return;
        }
        String resource = seg[2];
        if (seg.length == 3 && resource.equals("health")) {
            if (!allow(ex, method, "GET")) {
                return;
            }
            send(ex, 200, "{\"status\":\"UP\"}");
        } else if (seg.length == 3 && resource.equals("openapi.yaml")) {
            if (!allow(ex, method, "GET")) {
                return;
            }
            sendContract(ex);
        } else if (seg.length == 3 && resource.equals("offering")) {
            if (!allow(ex, method, "GET")) {
                return;
            }
            send(ex, 200, Json.snapshot(service.getSnapshot()));
        } else if (seg.length == 5 && resource.equals("offering") && seg[3].equals("enrollments")) {
            String learnerId = decode(seg[4]);
            if (method.equals("PUT")) {
                var result = service.enroll(learnerId);
                send(ex, HttpStatusMapper.forEnroll(result.status()), Json.enrollResult(result));
            } else if (method.equals("DELETE")) {
                var result = service.drop(learnerId);
                send(ex, HttpStatusMapper.forDrop(result.status()), Json.dropResult(result));
            } else {
                methodNotAllowed(ex, "PUT, DELETE");
            }
        } else if (seg.length == 4 && resource.equals("learners")) {
            if (!allow(ex, method, "PUT")) {
                return;
            }
            putLearner(ex, decode(seg[3]));
        } else {
            notFound(ex);
        }
    }

    private void putLearner(HttpExchange ex, String learnerId) throws IOException {
        try {
            Set<String> courses = new HashSet<>();
            String query = ex.getRequestURI().getRawQuery();
            if (query != null) {
                for (String pair : query.split("&")) {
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
            var learner = directory.registerLearner(learnerId, courses);
            send(ex, 200, Json.learner(learner));
        } catch (IllegalArgumentException e) {
            problem(ex, 400, "Bad Request", "BAD_REQUEST", e.getMessage());
        }
    }

    private boolean allow(HttpExchange ex, String method, String allowed) throws IOException {
        if (method.equals(allowed)) {
            return true;
        }
        methodNotAllowed(ex, allowed);
        return false;
    }

    private void methodNotAllowed(HttpExchange ex, String allowed) throws IOException {
        ex.getResponseHeaders().set("Allow", allowed);
        problem(ex, 405, "Method Not Allowed", "METHOD_NOT_ALLOWED", "Allowed: " + allowed);
    }

    private void notFound(HttpExchange ex) throws IOException {
        problem(ex, 404, "Not Found", "NOT_FOUND", "No such resource.");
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

    /** Percent-decodes a raw URL component; '+' is kept literal (path semantics). */
    static String decode(String raw) {
        return URLDecoder.decode(raw.replace("+", "%2B"), StandardCharsets.UTF_8);
    }

    static List<String> supportedRoutes() {
        return List.of("GET /v1/health", "GET /v1/openapi.yaml", "GET /v1/offering",
                "PUT /v1/offering/enrollments/{learnerId}", "DELETE /v1/offering/enrollments/{learnerId}",
                "PUT /v1/learners/{learnerId}");
    }
}
