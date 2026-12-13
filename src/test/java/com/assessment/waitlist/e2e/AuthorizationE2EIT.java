package com.assessment.waitlist.e2e;

import static com.assessment.waitlist.e2e.E2eClient.PREREQUISITE;
import static com.assessment.waitlist.e2e.E2eClient.assertProblem;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.assessment.waitlist.e2e.E2eClient.Api;
import com.assessment.waitlist.e2e.E2eClient.EnrollReply;
import com.assessment.waitlist.e2e.E2eClient.Reply;
import com.assessment.waitlist.model.OfferingSnapshot;
import java.util.List;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * A thin black-box slice of the access matrix (test-strategy 6.7; security-design 5.4). The full matrix is pinned by
 * the HTTP tests; here the built image with real tokens shows the same answers, and that a denial changes nothing.
 */
@Tag("e2e")
class AuthorizationE2EIT {
    private static E2eClient api;

    @BeforeAll
    static void connect() {
        api = E2eClient.connect("az");
    }

    @BeforeEach
    void reset() {
        api.reset();
    }

    @Test
    void aLearnerActingOnAnotherLearnersIdGets403AndChangesNothing() {
        String self = api.id("self");
        String other = api.id("other");
        api.putLearner(Api.ONE, self, PREREQUISITE);
        api.putLearner(Api.TWO, other, PREREQUISITE);
        String learnerToken = E2eTokens.learner(self);

        assertProblem(api.send(Api.ONE, learnerToken, "PUT", E2eClient.enrollmentPath(other)), 403, "FORBIDDEN");
        assertProblem(api.send(Api.TWO, learnerToken, "DELETE", E2eClient.enrollmentPath(other)), 403, "FORBIDDEN");
        OfferingSnapshot untouched = api.agreedSnapshot();
        assertEquals(List.of(), untouched.enrolledIds(), "a denied enroll must not register anyone");
        assertEquals(List.of(), untouched.waitlistIds());

        // The same token may act on its own id: the denial above was about the target, not the token.
        EnrollReply own = api.enroll(Api.TWO, learnerToken, self);
        assertTrue(own.is(201, "ENROLLED"), own.toString());
    }

    @Test
    void aLearnerReadingTheOfferingGets403() {
        for (Api instance : Api.values()) {
            assertProblem(api.send(instance, E2eTokens.learner(api.id("reader")), "GET", "/v1/offering"),
                    403, "FORBIDDEN");
        }
    }

    @Test
    void aRegistrarPuttingALearnerGets403AndNoLearnerIsStored() {
        String ghost = api.id("ghost");
        assertProblem(api.send(Api.ONE, E2eTokens.registrar(), "PUT",
                "/v1/learners/" + ghost + "?completedCourses=" + PREREQUISITE), 403, "FORBIDDEN");
        // Nothing was stored: the registrar may enroll anyone, and this learner is unknown.
        EnrollReply unknown = api.enroll(Api.TWO, E2eTokens.registrar(), ghost);
        assertTrue(unknown.is(404, "LEARNER_NOT_FOUND"), unknown.toString());
    }

    @Test
    void anExpiredTokenGets401WithAnInvalidTokenChallenge() {
        for (Api instance : Api.values()) {
            Reply reply = api.send(instance, E2eTokens.expired("e2e-admin", "ADMIN"), "GET", "/v1/offering");
            assertProblem(reply, 401, "UNAUTHORIZED");
            assertEquals("Bearer realm=\"waitlist\", error=\"invalid_token\"",
                    reply.headers().firstValue("WWW-Authenticate").orElse(null));
        }
    }
}
