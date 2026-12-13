package com.assessment.waitlist.e2e;

import static com.assessment.waitlist.e2e.E2eClient.PREREQUISITE;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.assessment.waitlist.e2e.E2eClient.Api;
import com.assessment.waitlist.e2e.E2eClient.DropReply;
import com.assessment.waitlist.e2e.E2eClient.EnrollReply;
import com.assessment.waitlist.model.OfferingSnapshot;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/** Skip and retain (test-strategy 6.7; PDF criterion 4): eligibility is evaluated live at promotion time. */
@Tag("e2e")
class PromotionSkipE2EIT {
    private static E2eClient api;

    @BeforeAll
    static void connect() {
        api = E2eClient.connect("ps");
    }

    @BeforeEach
    void reset() {
        api.reset();
    }

    @Test
    void anIneligibleHeadIsSkippedKeepsItsPlaceAndIsPromotedOnceEligibleAgain() {
        List<String> seated = List.of(api.id("e1"), api.id("e2"), api.id("e3"));
        String w1 = api.id("w1");
        String w2 = api.id("w2");
        String w3 = api.id("w3");
        List<String> queue = List.of(w1, w2, w3);
        int step = 0;
        for (String learnerId : seated) {
            api.putLearner(Api.alternate(step), learnerId, PREREQUISITE);
            EnrollReply r = api.enrollSelf(Api.alternate(++step), learnerId);
            assertTrue(r.is(201, "ENROLLED"), r.toString());
        }
        for (int i = 0; i < queue.size(); i++) {
            api.putLearner(Api.alternate(step), queue.get(i), PREREQUISITE);
            EnrollReply r = api.enrollSelf(Api.alternate(++step), queue.get(i));
            assertTrue(r.is(202, "WAITLISTED"), r.toString());
            assertEquals(i + 1, r.waitlistPosition(), r.toString());
        }

        // The head of the queue loses eligibility: the admin replaces its completed courses with none.
        api.putLearner(Api.TWO, w1);
        DropReply first = api.dropSelf(Api.ONE, seated.get(0));
        assertTrue(first.is(200, "DROPPED"), first.toString());
        assertEquals(w2, first.promotedLearnerId(), first.toString());
        assertEquals(List.of(w1), first.skippedLearnerIds(), first.toString());
        OfferingSnapshot skipped = api.agreedSnapshot();
        assertEquals(Set.of(seated.get(1), seated.get(2), w2), Set.copyOf(skipped.enrolledIds()), skipped.toString());
        assertEquals(List.of(w1, w3), skipped.waitlistIds(), "the skipped learner keeps its place at the head");
        E2eClient.assertConsistent(skipped, Set.of(w1));

        // Eligible again: the next drop promotes it, because it never lost its place.
        api.putLearner(Api.ONE, w1, PREREQUISITE);
        DropReply second = api.dropSelf(Api.TWO, seated.get(1));
        assertTrue(second.is(200, "DROPPED"), second.toString());
        assertEquals(w1, second.promotedLearnerId(), second.toString());
        assertEquals(List.of(), second.skippedLearnerIds(), second.toString());
        OfferingSnapshot end = api.agreedSnapshot();
        assertEquals(Set.of(seated.get(2), w2, w1), Set.copyOf(end.enrolledIds()), end.toString());
        assertEquals(List.of(w3), end.waitlistIds(), end.toString());
        E2eClient.assertConsistent(end, Set.of());
    }
}
