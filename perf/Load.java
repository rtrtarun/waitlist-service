// On-demand load script (docs/test-strategy.md 6.9, no gate). Run only through perf/run.sh.
// Usage: java perf/Load.java <clients> <requests> <runTag>. Reads E2E_BASE_URL and AUTH_* from the environment.
// Never prints the token or the secret.
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse.BodyHandlers;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.IntFunction;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

public class Load {
    static final HttpClient HTTP = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build();
    static String base;
    static String token;

    public static void main(String[] args) throws Exception {
        int clients = Integer.parseInt(args[0]);
        int requests = Integer.parseInt(args[1]);
        String run = args[2];
        base = System.getenv("E2E_BASE_URL");
        token = token();

        measure(10, requests, i -> send("PUT", "/v1/learners/" + run + i + "?completedCourses=CS101"), null);
        measure(clients, requests, i -> send("PUT", "/v1/offering/enrollments/" + run + i), "enroll");
        measure(clients, requests, i -> send("DELETE", "/v1/offering/enrollments/" + run + i), "drop");
    }

    static HttpRequest send(String method, String path) {
        return HttpRequest.newBuilder(URI.create(base + path)).timeout(Duration.ofSeconds(30))
                .header("Authorization", "Bearer " + token)
                .method(method, HttpRequest.BodyPublishers.noBody()).build();
    }

    /** Closed loop: each client sends its next request when the previous one has answered. */
    static void measure(int clients, int requests, IntFunction<HttpRequest> request, String label) throws Exception {
        long[] nanos = new long[requests];
        Map<Integer, Integer> statuses = new ConcurrentSkipListMap<>();
        var next = new java.util.concurrent.atomic.AtomicInteger();
        ExecutorService pool = Executors.newFixedThreadPool(clients);
        List<Future<?>> workers = new ArrayList<>();
        long start = System.nanoTime();
        for (int c = 0; c < clients; c++) {
            workers.add(pool.submit(() -> {
                for (int i = next.getAndIncrement(); i < requests; i = next.getAndIncrement()) {
                    long t = System.nanoTime();
                    int status = HTTP.send(request.apply(i), BodyHandlers.discarding()).statusCode();
                    nanos[i] = System.nanoTime() - t;
                    statuses.merge(status, 1, Integer::sum);
                }
                return null;
            }));
        }
        for (Future<?> worker : workers) {
            worker.get();
        }
        double seconds = (System.nanoTime() - start) / 1e9;
        pool.shutdown();
        if (statuses.keySet().stream().anyMatch(s -> s >= 300)) {
            throw new IllegalStateException("unexpected statuses " + statuses);
        }
        if (label == null) {
            return;
        }
        Arrays.sort(nanos);
        System.out.printf(Locale.ROOT, "RESULT %s clients=%d n=%d p50=%.1fms p95=%.1fms p99=%.1fms rps=%.0f statuses=%s%n",
                label, clients, requests, ms(nanos, 50), ms(nanos, 95), ms(nanos, 99), requests / seconds, statuses);
    }

    /** Nearest-rank percentile. */
    static double ms(long[] sorted, int percentile) {
        return sorted[(int) Math.ceil(percentile / 100.0 * sorted.length) - 1] / 1e6;
    }

    static String token() throws Exception {
        long now = System.currentTimeMillis() / 1000;
        String claims = "{\"iss\":\"" + System.getenv("AUTH_ISSUER") + "\",\"aud\":\"" + System.getenv("AUTH_AUDIENCE")
                + "\",\"sub\":\"perf-admin\",\"roles\":[\"ADMIN\"],\"iat\":" + now + ",\"exp\":" + (now + 900) + "}";
        String input = encode("{\"alg\":\"HS256\",\"typ\":\"JWT\"}".getBytes(StandardCharsets.UTF_8)) + "."
                + encode(claims.getBytes(StandardCharsets.UTF_8));
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(System.getenv("AUTH_HMAC_SECRET").getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        return input + "." + encode(mac.doFinal(input.getBytes(StandardCharsets.US_ASCII)));
    }

    static String encode(byte[] bytes) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }
}
