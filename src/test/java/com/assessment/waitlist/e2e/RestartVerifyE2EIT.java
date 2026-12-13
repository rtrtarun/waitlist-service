package com.assessment.waitlist.e2e;

import static com.assessment.waitlist.e2e.RestartSeedE2EIT.ENROLLED;
import static com.assessment.waitlist.e2e.RestartSeedE2EIT.WAITLIST;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.assessment.waitlist.e2e.E2eClient.Api;
import com.assessment.waitlist.e2e.E2eClient.DropReply;
import com.assessment.waitlist.model.OfferingSnapshot;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * Restart phase 3 of {@code scripts/e2e.sh} (test-strategy 6.7): runs in a new JVM after both API containers were
 * restarted (the script checks that they really were), and must not reset. The snapshot must equal what phase 2
 * seeded, through both instances, and a drop must promote the first seeded waitlisted learner: queue order survived.
 */
@Tag("restart-verify")
class RestartVerifyE2EIT {
    private static E2eClient api;

    @BeforeAll
    static void connect() {
        api = E2eClient.connect(RestartSeedE2EIT.PREFIX);
    }

    @Test
    void theSeededStateSurvivedTheRestartAndADropPromotesTheFirstSeededWaitlistedLearner() {
        assertEquals(RestartSeedE2EIT.seededState(), api.agreedSnapshot(), "state after restarting both API containers");

        DropReply drop = api.dropSelf(Api.TWO, ENROLLED.get(0));
        assertTrue(drop.is(200, "DROPPED"), drop.toString());
        assertEquals(WAITLIST.get(0), drop.promotedLearnerId(), "the first seeded waitlisted learner is promoted");
        assertEquals(List.of(), drop.skippedLearnerIds(), drop.toString());

        OfferingSnapshot end = api.agreedSnapshot();
        assertEquals(Set.of(ENROLLED.get(1), ENROLLED.get(2), WAITLIST.get(0)), Set.copyOf(end.enrolledIds()), end.toString());
        assertEquals(List.of(WAITLIST.get(1)), end.waitlistIds(), end.toString());
        E2eClient.assertConsistent(end, Set.of());
    }
}
