package com.assessment.waitlist.http;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.assessment.waitlist.api.StoreReadiness;
import com.assessment.waitlist.model.OfferingConfig;
import com.assessment.waitlist.service.InMemoryCourseOfferingService;
import com.assessment.waitlist.service.InMemoryLearnerDirectory;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** H2-02: GET /v1/health/ready over HTTP (public: no token needed). Every exchange is validated against openapi.yaml. */
class ReadinessHttpTest {
    private static final String READY = "/v1/health/ready";
    private static final String LEAKY_MESSAGE = "FATAL: password authentication failed for user \"waitlist\" jdbc:postgresql://db:5432";

    private final AtomicReference<StoreReadiness> store = new AtomicReference<>(() -> true);
    private WaitlistHttpServer server;
    private HttpClient client;
    private String base;

    @BeforeEach
    void start() throws Exception {
        var directory = new InMemoryLearnerDirectory();
        var service = new InMemoryCourseOfferingService(new OfferingConfig("CS201", 2, Set.of("CS101")), directory);
        server = new WaitlistHttpServer(HttpTestAuth.verifier(), HttpTestAuth.secured(service, directory),
                () -> store.get().isReady(), new InetSocketAddress(InetAddress.getLoopbackAddress(), 0));
        server.start();
        client = HttpClient.newHttpClient();
        base = "http://127.0.0.1:" + server.port();
    }

    @AfterEach
    void stop() {
        server.stop();
    }

    private HttpResponse<String> get(String token, String method, String path) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(base + path))
                .method(method, HttpRequest.BodyPublishers.noBody());
        if (token != null) {
            b.header("Authorization", "Bearer " + token);
        }
        return client.send(b.build(), HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> conforming(String token, String path) throws Exception {
        HttpResponse<String> res = get(token, "GET", path);
        OpenApiContract.assertConforms("GET", path, res.statusCode(), res.headers().firstValue("Content-Type").orElse(null), res.body(), OpenApiContract.headers(res));
        return res;
    }

    @Test
    void readyStoreAnswers200WithoutAToken() throws Exception {
        HttpResponse<String> res = conforming(null, READY);
        assertEquals(200, res.statusCode());
        assertEquals("{\"status\":\"READY\"}", res.body());
        assertEquals("application/json; charset=utf-8", res.headers().firstValue("Content-Type").orElseThrow());
    }

    @Test
    void theCallersTokenIsIgnoredWhetherBadOrOfAnyRole() throws Exception {
        assertEquals(200, conforming("not-a-token", READY).statusCode());
        for (String role : new String[] {"LEARNER", "REGISTRAR", "ADMIN"}) {
            assertEquals(200, conforming(HttpTestAuth.token("someone", role), READY).statusCode(), role);
        }
    }

    @Test
    void notReadyStoreAnswers503WithFixedProblemBodyWithoutAToken() throws Exception {
        store.set(() -> false);
        HttpResponse<String> res = conforming(null, READY);
        assertEquals(503, res.statusCode());
        assertEquals("application/problem+json; charset=utf-8", res.headers().firstValue("Content-Type").orElseThrow());
        assertEquals("{\"type\":\"urn:waitlist:problem:service-unavailable\",\"title\":\"Service Unavailable\","
                + "\"status\":503,\"detail\":\"The service is not ready to serve requests.\","
                + "\"code\":\"SERVICE_UNAVAILABLE\"}", res.body());
    }

    @Test
    void aCheckThatThrowsIsNotReadyAndItsMessageNeverReachesTheClient() throws Exception {
        store.set(() -> {
            throw new IllegalStateException(LEAKY_MESSAGE);
        });
        HttpResponse<String> res = conforming(null, READY);
        assertEquals(503, res.statusCode());
        assertFalse(res.body().contains("password"), res.body());
        assertFalse(res.body().contains("jdbc"), res.body());
        assertFalse(res.body().contains("FATAL"), res.body());
    }

    @Test
    void recoversWithoutRestartWhenTheStoreReturns() throws Exception {
        store.set(() -> false);
        assertEquals(503, conforming(null, READY).statusCode());
        store.set(() -> true);
        assertEquals(200, conforming(null, READY).statusCode());
    }

    @Test
    void livenessDoesNotDependOnTheStore() throws Exception {
        store.set(() -> false);
        HttpResponse<String> res = conforming(null, "/v1/health");
        assertEquals(200, res.statusCode());
        assertEquals("{\"status\":\"UP\"}", res.body());
    }

    @Test
    void otherMethodsStayProtectedAndSubpathsAre404() throws Exception {
        HttpResponse<String> none = get(null, "POST", READY);
        OpenApiContract.assertUndocumented("validation.request.operation.notAllowed", "POST", READY,
                none.statusCode(), none.headers().firstValue("Content-Type").orElse(null), none.body(), OpenApiContract.headers(none));
        assertEquals(401, none.statusCode());
        assertTrue(none.headers().firstValue("WWW-Authenticate").isPresent());

        HttpResponse<String> post = get(HttpTestAuth.admin(), "POST", READY);
        OpenApiContract.assertUndocumented("validation.request.operation.notAllowed", "POST", READY,
                post.statusCode(), post.headers().firstValue("Content-Type").orElse(null), post.body(), OpenApiContract.headers(post));
        assertEquals(405, post.statusCode());
        assertEquals("GET", post.headers().firstValue("Allow").orElseThrow());
        assertEquals(404, get(null, "GET", READY + "/x").statusCode());
    }
}
