package com.assessment.waitlist.e2e;

import static com.assessment.waitlist.e2e.E2eClient.CAPACITY;
import static com.assessment.waitlist.e2e.E2eClient.PREREQUISITE;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.assessment.waitlist.e2e.E2eClient.Api;
import com.assessment.waitlist.e2e.E2eClient.Call;
import com.assessment.waitlist.e2e.E2eClient.DropReply;
import com.assessment.waitlist.e2e.E2eClient.EnrollReply;
import com.assessment.waitlist.e2e.E2eClient.Reply;
import com.assessment.waitlist.model.OfferingSnapshot;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.stream.IntStream;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * Concurrency across two API instances on one database (test-strategy 6.7; PDF criteria 2, 3 and 6). Every request
 * of a burst is released by one latch, and worker {@code i} calls instance {@code i % 2}. The assertions depend only
 * on what must hold under any interleaving (the offering row lock serializes operations), never on timing.
 */
@Tag("e2e")
class ConcurrencyE2EIT {
    private static final int LEARNERS = 40;
    private static final int WAITLISTED = LEARNERS - CAPACITY;
    private static E2eClient api;

    @BeforeAll
    static void connect() {
        api = E2eClient.connect("cc");
    }

    @BeforeEach
    void reset() {
        api.reset();
    }

    @Test
    void parallelEnrollsThenMixedDropsAndReEnrollsAcrossBothInstancesKeepEveryInvariant() {
        List<String> learners = IntStream.range(0, LEARNERS).mapToObj(i -> api.id(String.format("%02d", i))).toList();
        for (int i = 0; i < LEARNERS; i++) {
            api.putLearner(Api.alternate(i), learners.get(i), PREREQUISITE);
        }

        // Burst 1: 40 eligible learners enroll at once, alternating between e2eapi and e2eapi2.
        List<Call> enrolls = new ArrayList<>();
        for (int i = 0; i < LEARNERS; i++) {
            String learnerId = learners.get(i);
            enrolls.add(api.call(Api.alternate(i), E2eTokens.learner(learnerId), "PUT", E2eClient.enrollmentPath(learnerId)));
        }
        List<EnrollReply> enrolled = new ArrayList<>();
        List<EnrollReply> waitlisted = new ArrayList<>();
        for (Reply reply : E2eClient.burst(enrolls)) {
            EnrollReply r = EnrollReply.of(reply);
            if (r.is(201, "ENROLLED")) {
                enrolled.add(r);
            } else if (r.is(202, "WAITLISTED")) {
                waitlisted.add(r);
            } else {
                throw new AssertionError("unexpected enroll outcome: " + r);
            }
        }
        assertEquals(CAPACITY, enrolled.size(), "exactly the capacity is enrolled");
        assertEquals(WAITLISTED, waitlisted.size());
        assertEquals(IntStream.rangeClosed(1, WAITLISTED).boxed().toList(),
                waitlisted.stream().map(EnrollReply::waitlistPosition).sorted().toList(), "unique positions 1 to 37");

        OfferingSnapshot afterEnrolls = api.agreedSnapshot();
        E2eClient.assertConsistent(afterEnrolls, Set.of());
        assertEquals(learnerIds(enrolled), Set.copyOf(afterEnrolls.enrolledIds()), "reported seats are the stored seats");
        assertEquals(0, afterEnrolls.availableSeats());
        assertEquals(WAITLISTED, afterEnrolls.waitlistIds().size());
        for (EnrollReply r : waitlisted) {
            assertEquals(r.learnerId(), afterEnrolls.waitlistIds().get(r.waitlistPosition() - 1),
                    "the position reported to the learner is its place in the stored queue");
        }
        List<String> queue = afterEnrolls.waitlistIds();

        // Setup for burst 2, one at a time: the last ten in the queue leave it, so that they can re-enroll.
        List<String> reEnrollers = queue.subList(WAITLISTED - 10, WAITLISTED);
        for (int i = 0; i < reEnrollers.size(); i++) {
            DropReply d = api.dropSelf(Api.alternate(i), reEnrollers.get(i));
            assertTrue(d.is(200, "REMOVED_FROM_WAITLIST"), d.toString());
            assertNull(d.promotedLearnerId(), d.toString());
        }

        // Burst 2: 20 at once across both instances. The three seated learners drop (each drop promotes inside its
        // own transaction, so the offering is never seen with an open seat); seven learners leave the queue from
        // positions 21 to 27, which the three promotions cannot reach; the ten who left re-enroll.
        List<String> seated = afterEnrolls.enrolledIds();
        List<String> leavers = queue.subList(20, 27);
        List<Call> mixed = new ArrayList<>();
        for (String learnerId : seated) {
            mixed.add(api.call(Api.alternate(mixed.size()), E2eTokens.learner(learnerId), "DELETE",
                    E2eClient.enrollmentPath(learnerId)));
        }
        for (String learnerId : leavers) {
            mixed.add(api.call(Api.alternate(mixed.size()), E2eTokens.learner(learnerId), "DELETE",
                    E2eClient.enrollmentPath(learnerId)));
        }
        for (String learnerId : reEnrollers) {
            mixed.add(api.call(Api.alternate(mixed.size()), E2eTokens.learner(learnerId), "PUT",
                    E2eClient.enrollmentPath(learnerId)));
        }
        List<Reply> replies = E2eClient.burst(mixed);

        Set<String> promoted = new HashSet<>();
        for (int i = 0; i < replies.size(); i++) {
            Reply reply = replies.get(i);
            if (i < seated.size()) {
                DropReply d = DropReply.of(reply);
                assertTrue(d.is(200, "DROPPED"), d.toString());
                assertNotNull(d.promotedLearnerId(), "an enrolled drop must promote while eligible learners wait: " + d);
                assertTrue(promoted.add(d.promotedLearnerId()), "promoted twice: " + d);
                assertEquals(List.of(), d.skippedLearnerIds(), d.toString());
            } else if (i < seated.size() + leavers.size()) {
                DropReply d = DropReply.of(reply);
                assertTrue(d.is(200, "REMOVED_FROM_WAITLIST"), d.toString());
                assertNull(d.promotedLearnerId(), "a waitlist drop must not promote: " + d);
            } else {
                EnrollReply r = EnrollReply.of(reply);
                assertTrue(r.is(202, "WAITLISTED"), "no enroll may find an open seat: " + r);
            }
        }
        assertEquals(Set.copyOf(queue.subList(0, CAPACITY)), promoted,
                "promotions on both instances take the earliest waitlisted learners");

        OfferingSnapshot end = api.agreedSnapshot();
        E2eClient.assertConsistent(end, Set.of()); // invariants, and no seat open while an eligible learner waits
        assertEquals(promoted, Set.copyOf(end.enrolledIds()), end.toString());
        assertEquals(0, end.availableSeats(), end.toString());
        List<String> stayed = queue.subList(CAPACITY, 20);
        assertEquals(stayed.size() + reEnrollers.size(), end.waitlistIds().size(), end.toString());
        assertEquals(stayed, end.waitlistIds().subList(0, stayed.size()), "queue order of those who stayed changed");
        assertEquals(Set.copyOf(reEnrollers), Set.copyOf(end.waitlistIds().subList(stayed.size(), end.waitlistIds().size())),
                "re-enrolled learners must join the tail");
    }

    private static Set<String> learnerIds(List<EnrollReply> replies) {
        Set<String> ids = new HashSet<>();
        replies.forEach(r -> ids.add(r.learnerId()));
        return ids;
    }
}
