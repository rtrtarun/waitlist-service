package com.assessment.waitlist.e2e;

import static com.assessment.waitlist.e2e.E2eClient.PREREQUISITE;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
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

/**
 * Enrollment journey (test-strategy 6.7; PDF criteria 1, 2, 3 and 5). Learners act for themselves, and consecutive
 * steps go to different API instances, so each step also proves the instances share one database.
 */
@Tag("e2e")
class EnrollmentJourneyE2EIT {
    private static E2eClient api;

    @BeforeAll
    static void connect() {
        api = E2eClient.connect("ej");
    }

    @BeforeEach
    void reset() {
        api.reset();
    }

    @Test
    void seatsThenQueueRejectionsAndADropPromotingTheFirstEligibleWaitlistedLearner() {
        String a1 = api.id("a1");
        String a2 = api.id("a2");
        String a3 = api.id("a3");
        String a4 = api.id("a4");
        String a5 = api.id("a5");
        String a6 = api.id("a6");
        String noPrereq = api.id("n1");
        List<String> eligible = List.of(a1, a2, a3, a4, a5, a6);
        for (int i = 0; i < eligible.size(); i++) {
            api.putLearner(Api.alternate(i), eligible.get(i), PREREQUISITE);
        }
        api.putLearner(Api.ONE, noPrereq, "MATH100"); // registered, but without CS101

        // Three seats, then the FIFO waitlist.
        assertEnrolled(api.enrollSelf(Api.ONE, a1), a1);
        assertEnrolled(api.enrollSelf(Api.TWO, a2), a2);
        assertEnrolled(api.enrollSelf(Api.ONE, a3), a3);
        assertWaitlisted(api.enrollSelf(Api.TWO, a4), a4, 1);
        assertWaitlisted(api.enrollSelf(Api.ONE, a5), a5, 2);
        assertWaitlisted(api.enrollSelf(Api.TWO, a6), a6, 3);

        // A duplicate is 409 and creates nothing; an ineligible learner is 422 and is never waitlisted.
        OfferingSnapshot full = api.agreedSnapshot();
        EnrollReply duplicate = api.enrollSelf(Api.TWO, a1);
        assertTrue(duplicate.is(409, "ALREADY_ENROLLED"), duplicate.toString());
        EnrollReply duplicateWaiting = api.enrollSelf(Api.ONE, a4);
        assertTrue(duplicateWaiting.is(409, "ALREADY_WAITLISTED"), duplicateWaiting.toString());
        assertEquals(1, duplicateWaiting.waitlistPosition(), duplicateWaiting.toString());
        EnrollReply ineligible = api.enrollSelf(Api.TWO, noPrereq);
        assertTrue(ineligible.is(422, "PREREQUISITE_NOT_MET"), ineligible.toString());
        assertEquals(List.of(PREREQUISITE), ineligible.missingPrerequisites(), ineligible.toString());
        assertNull(ineligible.waitlistPosition(), ineligible.toString());
        assertEquals(full, api.agreedSnapshot(), "rejected requests must change nothing");

        // A drop opens a seat: the first eligible waitlisted learner is promoted.
        DropReply drop = api.dropSelf(Api.ONE, a2);
        assertTrue(drop.is(200, "DROPPED"), drop.toString());
        assertEquals(a4, drop.promotedLearnerId(), drop.toString());
        assertEquals(List.of(), drop.skippedLearnerIds(), drop.toString());

        // A waitlist drop promotes nobody: a6, still waiting, stays waitlisted.
        DropReply leave = api.dropSelf(Api.TWO, a5);
        assertTrue(leave.is(200, "REMOVED_FROM_WAITLIST"), leave.toString());
        assertNull(leave.promotedLearnerId(), leave.toString());

        // A repeated drop is 404 and changes nothing.
        OfferingSnapshot before = api.agreedSnapshot();
        DropReply again = api.dropSelf(Api.ONE, a2);
        assertTrue(again.is(404, "NOT_ENROLLED"), again.toString());
        DropReply againFromQueue = api.dropSelf(Api.TWO, a5);
        assertTrue(againFromQueue.is(404, "NOT_ENROLLED"), againFromQueue.toString());

        OfferingSnapshot end = api.agreedSnapshot();
        assertEquals(before, end, "a repeated drop must change nothing");
        assertEquals(Set.of(a1, a3, a4), Set.copyOf(end.enrolledIds()), end.toString());
        assertEquals(List.of(a6), end.waitlistIds(), end.toString());
        assertEquals(0, end.availableSeats(), end.toString());
        E2eClient.assertConsistent(end, Set.of());
    }

    private static void assertEnrolled(EnrollReply reply, String learnerId) {
        assertTrue(reply.is(201, "ENROLLED"), reply.toString());
        assertEquals(learnerId, reply.learnerId(), reply.toString());
        assertNull(reply.waitlistPosition(), reply.toString());
    }

    private static void assertWaitlisted(EnrollReply reply, String learnerId, int position) {
        assertTrue(reply.is(202, "WAITLISTED"), reply.toString());
        assertEquals(learnerId, reply.learnerId(), reply.toString());
        assertEquals(position, reply.waitlistPosition(), reply.toString());
    }
}
