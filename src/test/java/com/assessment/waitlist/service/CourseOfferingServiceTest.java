package com.assessment.waitlist.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.assessment.waitlist.model.DropResult;
import com.assessment.waitlist.model.DropStatus;
import com.assessment.waitlist.model.EnrollResult;
import com.assessment.waitlist.model.EnrollStatus;
import com.assessment.waitlist.model.Learner;
import com.assessment.waitlist.model.OfferingConfig;
import com.assessment.waitlist.model.OfferingSnapshot;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class CourseOfferingServiceTest {
    private static final String PREREQ = "CS101";

    private InMemoryLearnerDirectory directory;
    private InMemoryCourseOfferingService service;

    @BeforeEach
    void setUp() {
        directory = new InMemoryLearnerDirectory();
        service = newService(2);
    }

    private InMemoryCourseOfferingService newService(int capacity) {
        return new InMemoryCourseOfferingService(new OfferingConfig("CS201", capacity, Set.of(PREREQ)), directory);
    }

    private void eligible(String... ids) {
        for (String id : ids) {
            directory.registerLearner(id, Set.of(PREREQ));
        }
    }

    private void assertInvariants(OfferingSnapshot s) {
        assertTrue(s.enrolledIds().size() <= s.capacity(), "enrolled exceeds capacity");
        assertEquals(s.capacity() - s.enrolledIds().size(), s.availableSeats());
        assertEquals(s.enrolledIds().size(), new HashSet<>(s.enrolledIds()).size(), "duplicate enrolled");
        assertEquals(s.waitlistIds().size(), new HashSet<>(s.waitlistIds()).size(), "duplicate waitlisted");
        Set<String> overlap = new HashSet<>(s.enrolledIds());
        overlap.retainAll(s.waitlistIds());
        assertTrue(overlap.isEmpty(), "learner both enrolled and waitlisted: " + overlap);
    }

    // ---- Config & model validation ----

    @Test
    void invalidConfigIsRejected() {
        assertThrows(IllegalArgumentException.class, () -> new OfferingConfig("X", 0, Set.of()));
        assertThrows(IllegalArgumentException.class, () -> new OfferingConfig("X", -1, Set.of()));
        assertThrows(IllegalArgumentException.class, () -> new OfferingConfig(null, 1, Set.of()));
        assertThrows(IllegalArgumentException.class, () -> new OfferingConfig(" ", 1, Set.of()));
        assertThrows(IllegalArgumentException.class, () -> new OfferingConfig(" X ", 1, Set.of()));
        assertThrows(IllegalArgumentException.class, () -> new OfferingConfig("X", 1, null));
        assertThrows(IllegalArgumentException.class, () -> new OfferingConfig("X", 1, Set.of(" ")));
    }

    @Test
    void invalidLearnerIsRejected() {
        assertThrows(IllegalArgumentException.class, () -> new Learner(null, Set.of()));
        assertThrows(IllegalArgumentException.class, () -> new Learner(" s1", Set.of()));
        assertThrows(IllegalArgumentException.class, () -> new Learner("s1", null));
        assertThrows(IllegalArgumentException.class, () -> new Learner("s1", Set.of("")));
    }

    @Test
    void directoryDefensivelyCopiesCompletedCourses() {
        Set<String> courses = new HashSet<>(Set.of(PREREQ));
        directory.registerLearner("s1", courses);
        courses.clear();
        assertEquals(EnrollStatus.ENROLLED, service.enroll("s1").status());
    }

    @Test
    void updatingUnregisteredLearnerThrows() {
        assertThrows(IllegalArgumentException.class, () -> directory.updateCompletedCourses("ghost", Set.of()));
    }

    // ---- Available capacity ----

    @Test
    void eligibleLearnerEnrollsWhenSeatsAvailable() {
        eligible("s1", "s2");
        EnrollResult r1 = service.enroll("s1");
        assertEquals(EnrollStatus.ENROLLED, r1.status());
        assertEquals(1, service.getSnapshot().availableSeats());
        service.enroll("s2");
        OfferingSnapshot s = service.getSnapshot();
        assertEquals(List.of("s1", "s2"), s.enrolledIds());
        assertEquals(0, s.availableSeats());
        assertInvariants(s);
    }

    // ---- Full capacity & waitlist ----

    @Test
    void learnersBeyondCapacityAreWaitlistedWithPositions() {
        eligible("s1", "s2", "s3", "s4");
        service.enroll("s1");
        service.enroll("s2");
        EnrollResult w1 = service.enroll("s3");
        EnrollResult w2 = service.enroll("s4");
        assertEquals(EnrollStatus.WAITLISTED, w1.status());
        assertEquals(Optional.of(1), w1.waitlistPosition());
        assertEquals(Optional.of(2), w2.waitlistPosition());
        OfferingSnapshot s = service.getSnapshot();
        assertEquals(2, s.enrolledIds().size());
        assertEquals(List.of("s3", "s4"), s.waitlistIds());
        assertInvariants(s);
    }

    // ---- Duplicates ----

    @Test
    void duplicateEnrollmentsCreateNoDuplicateRecords() {
        eligible("s1", "s2", "s3", "s4");
        service.enroll("s1");
        service.enroll("s2");
        service.enroll("s3");
        service.enroll("s4");
        assertEquals(EnrollStatus.ALREADY_ENROLLED, service.enroll("s1").status());
        EnrollResult dup = service.enroll("s4");
        assertEquals(EnrollStatus.ALREADY_WAITLISTED, dup.status());
        assertEquals(Optional.of(2), dup.waitlistPosition());
        OfferingSnapshot s = service.getSnapshot();
        assertEquals(List.of("s1", "s2"), s.enrolledIds());
        assertEquals(List.of("s3", "s4"), s.waitlistIds());
    }

    // ---- FIFO promotion ----

    @Test
    void dropPromotesEarliestWaitlistedLearner() {
        eligible("s1", "s2", "s3", "s4");
        for (String id : List.of("s1", "s2", "s3", "s4")) {
            service.enroll(id);
        }
        DropResult r = service.drop("s1");
        assertEquals(DropStatus.DROPPED, r.status());
        assertEquals(Optional.of("s3"), r.promotedLearnerId());
        assertTrue(r.skippedLearnerIds().isEmpty());
        OfferingSnapshot s = service.getSnapshot();
        assertEquals(List.of("s2", "s3"), s.enrolledIds());
        assertEquals(List.of("s4"), s.waitlistIds());
        assertEquals(0, s.availableSeats());
        assertInvariants(s);
    }

    @Test
    void dropWithEmptyWaitlistOpensSeat() {
        eligible("s1");
        service.enroll("s1");
        DropResult r = service.drop("s1");
        assertEquals(DropStatus.DROPPED, r.status());
        assertTrue(r.promotedLearnerId().isEmpty());
        assertEquals(2, service.getSnapshot().availableSeats());
    }

    // ---- Prerequisite failure ----

    @Test
    void ineligibleLearnerIsRejectedWhenSeatsOpenOrFull() {
        directory.registerLearner("weak", Set.of());
        EnrollResult open = service.enroll("weak");
        assertEquals(EnrollStatus.PREREQUISITE_NOT_MET, open.status());
        assertEquals(Set.of(PREREQ), open.missingPrerequisites());

        eligible("s1", "s2");
        service.enroll("s1");
        service.enroll("s2");
        EnrollResult full = service.enroll("weak");
        assertEquals(EnrollStatus.PREREQUISITE_NOT_MET, full.status());
        OfferingSnapshot s = service.getSnapshot();
        assertEquals(List.of("s1", "s2"), s.enrolledIds());
        assertTrue(s.waitlistIds().isEmpty());
    }

    @Test
    void unknownLearnerIsRejected() {
        assertEquals(EnrollStatus.LEARNER_NOT_FOUND, service.enroll("ghost").status());
        assertTrue(service.getSnapshot().enrolledIds().isEmpty());
    }

    // ---- Skip-and-retain ----

    @Test
    void ineligibleLearnerAtFrontIsSkippedButRetainedThenPromotedLater() {
        eligible("s1", "s2", "l1", "l2", "l3");
        for (String id : List.of("s1", "s2", "l1", "l2", "l3")) {
            service.enroll(id);
        }
        directory.updateCompletedCourses("l1", Set.of()); // revoked after joining

        DropResult r = service.drop("s1");
        assertEquals(Optional.of("l2"), r.promotedLearnerId());
        assertEquals(List.of("l1"), r.skippedLearnerIds());
        assertEquals(List.of("l1", "l3"), service.getSnapshot().waitlistIds());

        directory.updateCompletedCourses("l1", Set.of(PREREQ)); // regains prerequisite
        DropResult r2 = service.drop("s2");
        assertEquals(Optional.of("l1"), r2.promotedLearnerId());
        OfferingSnapshot s = service.getSnapshot();
        assertEquals(List.of("l2", "l1"), s.enrolledIds());
        assertEquals(List.of("l3"), s.waitlistIds());
        assertInvariants(s);
    }

    @Test
    void whenEveryWaitlistedLearnerIsIneligibleNobodyIsPromoted() {
        eligible("s1", "s2", "l1", "l2");
        for (String id : List.of("s1", "s2", "l1", "l2")) {
            service.enroll(id);
        }
        directory.updateCompletedCourses("l1", Set.of());
        directory.updateCompletedCourses("l2", Set.of());

        DropResult r = service.drop("s1");
        assertTrue(r.promotedLearnerId().isEmpty());
        assertEquals(List.of("l1", "l2"), r.skippedLearnerIds());
        OfferingSnapshot s = service.getSnapshot();
        assertEquals(List.of("l1", "l2"), s.waitlistIds());
        assertEquals(1, s.availableSeats());
    }

    @Test
    void removedLearnerOnWaitlistIsSkipped() {
        eligible("s1", "s2", "l1", "l2");
        for (String id : List.of("s1", "s2", "l1", "l2")) {
            service.enroll(id);
        }
        directory.removeLearner("l1");
        DropResult r = service.drop("s1");
        assertEquals(Optional.of("l2"), r.promotedLearnerId());
        assertEquals(List.of("l1"), r.skippedLearnerIds());
    }

    @Test
    void directoryFailureForOneCandidateDuringPromotionDoesNotLoseSeatOrOrder() {
        eligible("s1", "s2", "bad", "ok");
        AtomicBoolean directoryDown = new AtomicBoolean(false);
        InMemoryCourseOfferingService svc = new InMemoryCourseOfferingService(
                new OfferingConfig("CS201", 2, Set.of(PREREQ)), id -> {
                    if (directoryDown.get() && id.equals("bad")) {
                        throw new IllegalStateException("directory down");
                    }
                    return directory.findLearner(id);
                });
        for (String id : List.of("s1", "s2", "bad", "ok")) {
            svc.enroll(id);
        }
        directoryDown.set(true);

        DropResult r = svc.drop("s1");
        assertEquals(DropStatus.DROPPED, r.status());
        assertEquals(Optional.of("ok"), r.promotedLearnerId());
        assertEquals(List.of("bad"), r.skippedLearnerIds());
        OfferingSnapshot s = svc.getSnapshot();
        assertEquals(List.of("s2", "ok"), s.enrolledIds());
        assertEquals(List.of("bad"), s.waitlistIds());
        assertInvariants(s);
    }

    // ---- Waitlist drop & re-enroll ----

    @Test
    void droppingWaitlistedLearnerDoesNotPromoteAndReenrollGoesToTail() {
        eligible("s1", "s2", "w1", "w2");
        for (String id : List.of("s1", "s2", "w1", "w2")) {
            service.enroll(id);
        }
        DropResult r = service.drop("w1");
        assertEquals(DropStatus.REMOVED_FROM_WAITLIST, r.status());
        assertTrue(r.promotedLearnerId().isEmpty());
        assertEquals(List.of("s1", "s2"), service.getSnapshot().enrolledIds());

        EnrollResult again = service.enroll("w1");
        assertEquals(EnrollStatus.WAITLISTED, again.status());
        assertEquals(Optional.of(2), again.waitlistPosition());
        assertEquals(List.of("w2", "w1"), service.getSnapshot().waitlistIds());
    }

    // ---- Invalid & repeated drops ----

    @Test
    void invalidIdsReturnInvalidRequestAndLeaveStateUnchanged() {
        eligible("s1");
        service.enroll("s1");
        OfferingSnapshot before = service.getSnapshot();
        for (String bad : new String[] {null, "", "   ", " s1 "}) {
            assertEquals(DropStatus.INVALID_REQUEST, service.drop(bad).status());
            assertEquals(EnrollStatus.INVALID_REQUEST, service.enroll(bad).status());
        }
        assertEquals(before, service.getSnapshot());
    }

    @Test
    void unknownAndRepeatedDropsReturnNotEnrolled() {
        eligible("s1");
        service.enroll("s1");
        assertEquals(DropStatus.DROPPED, service.drop("s1").status());
        OfferingSnapshot afterFirst = service.getSnapshot();
        assertEquals(DropStatus.NOT_ENROLLED, service.drop("s1").status());
        assertEquals(DropStatus.NOT_ENROLLED, service.drop("never-seen").status());
        assertEquals(afterFirst, service.getSnapshot());
    }

    @Test
    void snapshotIsImmutable() {
        eligible("s1");
        service.enroll("s1");
        OfferingSnapshot s = service.getSnapshot();
        assertThrows(UnsupportedOperationException.class, () -> s.enrolledIds().add("x"));
        assertNotNull(s);
        assertFalse(s.enrolledIds().isEmpty());
    }

    // ---- Concurrency ----

    @Test
    void concurrentEnrollsRespectCapacity() throws Exception {
        int threads = 20;
        InMemoryCourseOfferingService svc = newService(5);
        for (int i = 0; i < threads; i++) {
            eligible("s" + i);
        }
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch ready = new CountDownLatch(threads);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<EnrollResult>> futures = new ArrayList<>();
        for (int i = 0; i < threads; i++) {
            final String id = "s" + i;
            futures.add(pool.submit(() -> {
                ready.countDown();
                start.await();
                return svc.enroll(id);
            }));
        }
        assertTrue(ready.await(10, TimeUnit.SECONDS));
        start.countDown();
        int enrolledCount = 0;
        int waitlistedCount = 0;
        for (Future<EnrollResult> f : futures) {
            EnrollStatus st = f.get(10, TimeUnit.SECONDS).status();
            if (st == EnrollStatus.ENROLLED) {
                enrolledCount++;
            } else if (st == EnrollStatus.WAITLISTED) {
                waitlistedCount++;
            }
        }
        pool.shutdownNow();
        assertEquals(5, enrolledCount);
        assertEquals(15, waitlistedCount);
        OfferingSnapshot s = svc.getSnapshot();
        assertEquals(5, s.enrolledIds().size());
        assertEquals(15, s.waitlistIds().size());
        assertInvariants(s);
    }

    @Test
    void concurrentEnrollAndDropKeepInvariantsAndNeverLeaveSeatOpenWhileEligibleWait() throws Exception {
        int threads = 40;
        InMemoryCourseOfferingService svc = newService(5);
        for (int i = 0; i < threads; i++) {
            eligible("s" + i);
        }
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch ready = new CountDownLatch(threads);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<?>> futures = new ArrayList<>();
        for (int i = 0; i < threads; i++) {
            final String id = "s" + i;
            final boolean dropsToo = i % 2 == 0;
            futures.add(pool.submit(() -> {
                ready.countDown();
                start.await();
                svc.enroll(id);
                assertInvariants(svc.getSnapshot());
                if (dropsToo) {
                    svc.drop(id);
                    assertInvariants(svc.getSnapshot());
                }
                return null;
            }));
        }
        assertTrue(ready.await(10, TimeUnit.SECONDS));
        start.countDown();
        for (Future<?> f : futures) {
            f.get(10, TimeUnit.SECONDS);
        }
        pool.shutdownNow();
        OfferingSnapshot s = svc.getSnapshot();
        assertInvariants(s);
        // All learners are eligible, so a non-empty waitlist implies the offering is full.
        if (!s.waitlistIds().isEmpty()) {
            assertEquals(0, s.availableSeats());
        }
        // Odd-numbered learners never drop: 20 stay, so the offering must be full.
        assertEquals(5, s.enrolledIds().size());
    }
}
