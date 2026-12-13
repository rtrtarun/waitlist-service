package com.assessment.waitlist.e2e;

import static com.assessment.waitlist.e2e.E2eClient.assertProblem;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

import com.assessment.waitlist.e2e.E2eClient.Api;
import com.assessment.waitlist.e2e.E2eClient.Reply;
import com.assessment.waitlist.http.OpenApiContract;
import com.assessment.waitlist.model.OfferingSnapshot;
import com.assessment.waitlist.security.DevTokenCli;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.util.Set;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/** Smoke (test-strategy 6.7): public routes, the 401 problem, an admin read, and request ids, on both instances. */
@Tag("e2e")
class SmokeE2EIT {
    private static E2eClient api;

    @BeforeAll
    static void connect() {
        api = E2eClient.connect("sm");
    }

    @Test
    void healthReadinessAndContractArePublicOnBothInstances() {
        for (Api instance : Api.values()) {
            Reply health = api.send(instance, null, "GET", "/v1/health");
            assertEquals(200, health.status(), health.toString());
            assertEquals("{\"status\":\"UP\"}", health.body());

            Reply ready = api.send(instance, null, "GET", "/v1/health/ready");
            assertEquals(200, ready.status(), ready.toString());
            assertEquals("{\"status\":\"READY\"}", ready.body());

            Reply contract = api.send(instance, null, "GET", "/v1/openapi.yaml");
            assertEquals(200, contract.status(), contract.call().toString());
            // The deployed contract is the file every exchange here is validated against.
            assertEquals(OpenApiContract.specText(), contract.body(), "served contract differs from openapi.yaml");
        }
    }

    @Test
    void unauthenticatedOfferingReadIs401ProblemJsonWithABearerChallenge() {
        for (Api instance : Api.values()) {
            Reply reply = api.send(instance, null, "GET", "/v1/offering");
            assertProblem(reply, 401, "UNAUTHORIZED");
            assertEquals("Bearer realm=\"waitlist\"", reply.headers().firstValue("WWW-Authenticate").orElse(null));
        }
    }

    @Test
    void adminReadWorksWithATokenMintedInProcessByTheDevTokenTool() {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        int exit = DevTokenCli.run(new String[] {"e2e-smoke-admin", "ADMIN", "5"}, System.getenv(), Clock.systemUTC(),
                new PrintStream(out, true, StandardCharsets.UTF_8), new PrintStream(err, true, StandardCharsets.UTF_8));
        // DevTokenCli's diagnostics name variables only; the token itself (standard output) is never printed here.
        assertEquals(0, exit, "DevTokenCli failed: " + err.toString(StandardCharsets.UTF_8));
        String token = out.toString(StandardCharsets.UTF_8).strip();
        assertFalse(token.isEmpty(), "DevTokenCli printed no token");

        OfferingSnapshot first = null;
        for (Api instance : Api.values()) {
            Reply reply = api.send(instance, token, "GET", "/v1/offering");
            assertEquals(200, reply.status(), reply.toString());
            OfferingSnapshot snapshot = E2eClient.snapshotOf(reply);
            assertEquals(E2eClient.OFFERING_ID, snapshot.offeringId());
            assertEquals(E2eClient.CAPACITY, snapshot.capacity());
            E2eClient.assertConsistent(snapshot, Set.of());
            if (first == null) {
                first = snapshot;
            } else {
                assertEquals(first, snapshot, "both API instances must see the same offering");
            }
        }
    }

    @Test
    void aRequestIdIsGeneratedWhenNoneOrAnUnsafeOneIsSent() {
        // E2eClient.check asserts, for each: exactly one X-Request-Id, of the safe shape, not the inbound value.
        for (Api instance : Api.values()) {
            assertEquals(200, api.sendWithRequestId(instance, null, "GET", "/v1/health", null).status());
            assertEquals(200, api.sendWithRequestId(instance, null, "GET", "/v1/health", "not safe!").status());
            assertEquals(200, api.sendWithRequestId(instance, null, "GET", "/v1/health", "a".repeat(65)).status());
            Reply denied = api.sendWithRequestId(instance, null, "GET", "/v1/offering", "e2e-sm-" + instance);
            assertProblem(denied, 401, "UNAUTHORIZED");
            assertEquals("e2e-sm-" + instance, denied.headers().firstValue("X-Request-Id").orElseThrow(),
                    "a safe id is echoed on an error response too");
        }
    }
}
