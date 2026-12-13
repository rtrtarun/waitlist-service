package com.assessment.waitlist.e2e;

import static com.assessment.waitlist.e2e.E2eClient.PREREQUISITE;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.assessment.waitlist.e2e.E2eClient.Api;
import com.assessment.waitlist.e2e.E2eClient.EnrollReply;
import com.assessment.waitlist.model.OfferingSnapshot;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * Restart phase 2 of {@code scripts/e2e.sh} (test-strategy 6.7): resets, then builds a known state. The script then
 * restarts both API containers (the database keeps running) and phase 3, {@link RestartVerifyE2EIT}, checks it.
 * Tagged {@code restart-seed} so that only that phase runs it.
 */
@Tag("restart-seed")
class RestartSeedE2EIT {
    static final String PREFIX = "rs";
    static final List<String> ENROLLED = List.of(PREFIX + "-e1", PREFIX + "-e2", PREFIX + "-e3");
    static final List<String> WAITLIST = List.of(PREFIX + "-w1", PREFIX + "-w2");

    private static E2eClient api;

    @BeforeAll
    static void connect() {
        api = E2eClient.connect(PREFIX);
    }

    /** The state phase 2 leaves: 3 enrolled and 2 waitlisted, each list in enrollment order. */
    static OfferingSnapshot seededState() {
        return new OfferingSnapshot(E2eClient.OFFERING_ID, E2eClient.CAPACITY, ENROLLED, WAITLIST, 0);
    }

    @Test
    void seedsThreeEnrolledAndTwoWaitlistedInAKnownOrder() {
        api.reset();
        List<String> all = new ArrayList<>(ENROLLED);
        all.addAll(WAITLIST);
        for (int i = 0; i < all.size(); i++) {
            api.putLearner(Api.alternate(i), all.get(i), PREREQUISITE);
        }
        for (int i = 0; i < ENROLLED.size(); i++) {
            EnrollReply r = api.enrollSelf(Api.alternate(i), ENROLLED.get(i));
            assertTrue(r.is(201, "ENROLLED"), r.toString());
        }
        for (int i = 0; i < WAITLIST.size(); i++) {
            EnrollReply r = api.enrollSelf(Api.alternate(i + 1), WAITLIST.get(i));
            assertTrue(r.is(202, "WAITLISTED"), r.toString());
            assertEquals(i + 1, r.waitlistPosition(), r.toString());
        }
        assertEquals(seededState(), api.agreedSnapshot(), "seeded state");
    }
}
