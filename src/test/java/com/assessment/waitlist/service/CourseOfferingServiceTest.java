package com.assessment.waitlist.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.assessment.waitlist.api.CourseOfferingService;
import com.assessment.waitlist.api.LearnerRegistry;
import com.assessment.waitlist.model.CapacityResult;
import com.assessment.waitlist.model.CapacityStatus;
import com.assessment.waitlist.model.DropResult;
import com.assessment.waitlist.model.DropStatus;
import com.assessment.waitlist.model.EnrollResult;
import com.assessment.waitlist.model.EnrollStatus;
import com.assessment.waitlist.model.Learner;
import com.assessment.waitlist.model.OfferingConfig;
import com.assessment.waitlist.model.OfferingSnapshot;
import com.assessment.waitlist.model.OfferingSummary;
import com.assessment.waitlist.model.PromotionResult;
import com.assessment.waitlist.model.RegistrationState;
import com.assessment.waitlist.model.RegistrationStatus;
import com.assessment.waitlist.model.WaitlistPage;
import com.assessment.waitlist.model.WaitlistPageStatus;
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

/** Behavioral contract shared by every CourseOfferingService implementation. */
public abstract class CourseOfferingServiceTest {
    protected static final String PREREQ = "CS101";

    protected LearnerRegistry directory;
    protected CourseOfferingService service;

    protected abstract LearnerRegistry createRegistry();

    protected abstract CourseOfferingService createService(int capacity);

    /**
     * A fresh offering "CS201" with these prerequisites instead of {@link #PREREQ}. The two store suites override
     * it; a subclass that only borrows the assertions does not need to.
     */
    protected CourseOfferingService createService(int capacity, Set<String> prerequisites) {
        throw new UnsupportedOperationException("override createService(int, Set) to run this test");
    }

    @BeforeEach
    void setUp() {
        directory = createRegistry();
        service = newService(2);
    }

    protected CourseOfferingService newService(int capacity) {
        return createService(capacity);
    }

    protected void eligible(String... ids) {
        for (String id : ids) {
            directory.registerLearner(id, Set.of(PREREQ));
        }
    }

    protected void assertInvariants(OfferingSnapshot s) {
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
    void anOfferingWithoutPrerequisitesAdmitsEveryKnownLearner() {
        CourseOfferingService svc = createService(1, Set.of());
        directory.registerLearner("n1", Set.of());
        directory.registerLearner("n2", Set.of());

        assertEquals(EnrollStatus.ENROLLED, svc.enroll("n1").status());
        EnrollResult full = svc.enroll("n2");
        assertEquals(EnrollStatus.WAITLISTED, full.status());
        assertEquals(Optional.of(1), full.waitlistPosition());
        assertEquals(EnrollStatus.LEARNER_NOT_FOUND, svc.enroll("ghost").status());
        assertInvariants(svc.getSnapshot());
    }

    @Test
    void everyPrerequisiteIsRequiredNotJustOne() {
        CourseOfferingService svc = createService(2, Set.of(PREREQ, "MATH101"));
        directory.registerLearner("none", Set.of());
        directory.registerLearner("half", Set.of(PREREQ));
        directory.registerLearner("both", Set.of(PREREQ, "MATH101", "ART100"));

        EnrollResult none = svc.enroll("none");
        assertEquals(EnrollStatus.PREREQUISITE_NOT_MET, none.status());
        assertEquals(Set.of(PREREQ, "MATH101"), none.missingPrerequisites());
        EnrollResult half = svc.enroll("half");
        assertEquals(EnrollStatus.PREREQUISITE_NOT_MET, half.status());
        assertEquals(Set.of("MATH101"), half.missingPrerequisites());
        assertEquals(EnrollStatus.ENROLLED, svc.enroll("both").status());

        OfferingSnapshot s = svc.getSnapshot();
        assertEquals(List.of("both"), s.enrolledIds());
        assertTrue(s.waitlistIds().isEmpty());
        assertInvariants(s);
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
    void aNewEligibleLearnerTakesASeatLeftOpenBehindASkippedLearner() {
        eligible("s1", "s2", "w1", "n1");
        for (String id : List.of("s1", "s2", "w1")) {
            service.enroll(id);
        }
        directory.updateCompletedCourses("w1", Set.of());
        assertTrue(service.drop("s1").promotedLearnerId().isEmpty()); // w1 skipped, seat stays open

        assertEquals(EnrollStatus.ENROLLED, service.enroll("n1").status()); // not queued behind w1
        OfferingSnapshot s = service.getSnapshot();
        assertEquals(List.of("s2", "n1"), s.enrolledIds());
        assertEquals(List.of("w1"), s.waitlistIds());
        assertInvariants(s);
    }

    /**
     * Passive re-qualification (design-spec section 8): a skipped learner who regains the prerequisite while a seat
     * is open keeps its place and gets ALREADY_WAITLISTED on enroll; the next drop promotes it.
     */
    @Test
    void aSkippedLearnerWhoRegainsThePrerequisiteStaysWaitlistedUntilTheNextDrop() {
        eligible("s1", "s2", "w1");
        for (String id : List.of("s1", "s2", "w1")) {
            service.enroll(id);
        }
        directory.updateCompletedCourses("w1", Set.of());
        assertEquals(List.of("w1"), service.drop("s1").skippedLearnerIds());
        directory.updateCompletedCourses("w1", Set.of(PREREQ));

        EnrollResult again = service.enroll("w1");
        assertEquals(EnrollStatus.ALREADY_WAITLISTED, again.status());
        assertEquals(Optional.of(1), again.waitlistPosition());
        OfferingSnapshot open = service.getSnapshot();
        assertEquals(List.of("s2"), open.enrolledIds());
        assertEquals(List.of("w1"), open.waitlistIds());
        assertEquals(1, open.availableSeats());

        assertEquals(Optional.of("w1"), service.drop("s2").promotedLearnerId());
        OfferingSnapshot s = service.getSnapshot();
        assertEquals(List.of("w1"), s.enrolledIds());
        assertTrue(s.waitlistIds().isEmpty());
        assertInvariants(s);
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

    // ---- learner id rule (O6) ----

    @Test
    void idsWithControlCharactersOrPaddingAreInvalidEverywhereAndChangeNothing() {
        eligible("s1", "s2", "s3");
        for (String id : new String[] {"s1", "s2", "s3"}) {
            service.enroll(id);
        }
        OfferingSnapshot before = service.getSnapshot();
        for (String bad : new String[] {
                // control characters anywhere: newline, CR, tab, NUL, DEL, C1 (NEL and U+009F)
                "a\nb", "a\rb", "a\tb", "a\u0000b", "a\u007Fb", "a\u0085b", "a\u009Fb", "\u0001a", "a\u007F",
                // padding: NBSP and other Unicode spaces and separators, at either end or alone
                "\u00A0a", "a\u00A0", "\u00A0", "\u2003a", "a\u2007", "a\u202F", "\u3000", "\u2028a"}) {
            assertEquals(EnrollStatus.INVALID_REQUEST, service.enroll(bad).status(), bad);
            assertEquals(DropStatus.INVALID_REQUEST, service.drop(bad).status(), bad);
            assertEquals(status(bad, RegistrationState.INVALID_REQUEST), service.statusOf(bad), bad);
            assertThrows(IllegalArgumentException.class, () -> directory.registerLearner(bad, Set.of(PREREQ)), bad);
            assertThrows(IllegalArgumentException.class,
                    () -> directory.updateCompletedCourses(bad, Set.of(PREREQ)), bad);
        }
        assertEquals(before, service.getSnapshot());
    }

    @Test
    void innerSpacesAndZeroWidthCharactersStayValid() {
        CourseOfferingService svc = newService(10);
        // Inner spaces (ASCII, NBSP, em space, line separator) and zero-width characters are not control characters.
        String[] ids = {"a b", "a\u00A0b", "a\u2003b", "a\u2028b", "a\u200Bb", "\u200Ba", "a\uFEFF"};
        eligible(ids);
        for (String id : ids) {
            assertEquals(EnrollStatus.ENROLLED, svc.enroll(id).status(), id);
            assertEquals(status(id, RegistrationState.ENROLLED), svc.statusOf(id), id);
            assertEquals(DropStatus.DROPPED, svc.drop(id).status(), id);
        }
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

    // ---- own status (S1-10) ----

    private static RegistrationStatus status(String id, RegistrationState state) {
        return new RegistrationStatus(id, state, Optional.empty());
    }

    private static RegistrationStatus waitlisted(String id, int position) {
        return new RegistrationStatus(id, RegistrationState.WAITLISTED, Optional.of(position));
    }

    @Test
    void statusReportsEnrolledWaitlistedPositionAndNotPresent() {
        eligible("s1", "s2", "s3", "s4");
        for (String id : new String[] {"s1", "s2", "s3", "s4"}) {
            service.enroll(id);
        }
        assertEquals(status("s1", RegistrationState.ENROLLED), service.statusOf("s1"));
        assertEquals(waitlisted("s3", 1), service.statusOf("s3"));
        assertEquals(waitlisted("s4", 2), service.statusOf("s4"));
        assertEquals(status("ghost", RegistrationState.NOT_PRESENT), service.statusOf("ghost"));

        service.drop("s1"); // s3 is promoted, s4 moves up
        assertEquals(status("s1", RegistrationState.NOT_PRESENT), service.statusOf("s1"));
        assertEquals(status("s3", RegistrationState.ENROLLED), service.statusOf("s3"));
        assertEquals(waitlisted("s4", 1), service.statusOf("s4"));
        service.drop("s4");
        assertEquals(status("s4", RegistrationState.NOT_PRESENT), service.statusOf("s4"));
    }

    @Test
    void statusOfASkippedLearnerKeepsItsPositionAndChangesNothing() {
        eligible("s1", "s2", "s3", "s4");
        for (String id : new String[] {"s1", "s2", "s3", "s4"}) {
            service.enroll(id);
        }
        directory.updateCompletedCourses("s3", Set.of());
        service.drop("s1"); // s3 skipped and retained, s4 promoted
        OfferingSnapshot before = service.getSnapshot();
        assertEquals(waitlisted("s3", 1), service.statusOf("s3"));
        assertEquals(status("s4", RegistrationState.ENROLLED), service.statusOf("s4"));
        assertEquals(before, service.getSnapshot());
    }

    @Test
    void statusOfAnInvalidIdIsInvalidRequest() {
        for (String id : new String[] {null, "", " ", " s1", "s1 "}) {
            assertEquals(status(id, RegistrationState.INVALID_REQUEST), service.statusOf(id));
        }
    }

    @Test
    void statusDuringDropsIsAlwaysAConsistentState() throws Exception {
        eligible("s1", "s2", "s3");
        for (String id : new String[] {"s1", "s2", "s3"}) {
            service.enroll(id);
        }
        ExecutorService pool = Executors.newFixedThreadPool(2);
        CountDownLatch reading = new CountDownLatch(1);
        try {
            // The drop starts only once the reader has read, and the reader keeps reading until the drop has finished.
            Future<?> dropper = pool.submit(() -> {
                reading.await();
                return service.drop("s1");
            });
            Future<?> reader = pool.submit(() -> {
                boolean promoted = false;
                boolean dropDone;
                do {
                    dropDone = dropper.isDone(); // sampled before the read: the last read starts after the drop
                    RegistrationStatus s = service.statusOf("s3");
                    if (s.state() == RegistrationState.ENROLLED) {
                        promoted = true;
                    } else {
                        assertFalse(promoted, "a promoted learner was seen waiting again");
                        assertEquals(waitlisted("s3", 1), s);
                    }
                    assertFalse(dropDone && !promoted, "a read after the drop did not see the promotion");
                    reading.countDown();
                } while (!dropDone);
                return null;
            });
            reader.get(30, TimeUnit.SECONDS);
            dropper.get(30, TimeUnit.SECONDS);
        } finally {
            pool.shutdownNow();
        }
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
        CourseOfferingService svc = newService(5);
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
    void concurrentEnrollsOfOneLearnerRecordItOnce() throws Exception {
        CourseOfferingService svc = newService(1);
        eligible("dup", "s1", "w1");
        assertEquals(List.of(EnrollStatus.ENROLLED), distinctOutcomes(svc, "dup", 10, EnrollStatus.ALREADY_ENROLLED));

        svc.drop("dup");
        svc.enroll("s1"); // now full
        assertEquals(List.of(EnrollStatus.WAITLISTED), distinctOutcomes(svc, "w1", 10, EnrollStatus.ALREADY_WAITLISTED));
        OfferingSnapshot s = svc.getSnapshot();
        assertEquals(List.of("s1"), s.enrolledIds());
        assertEquals(List.of("w1"), s.waitlistIds());
        assertInvariants(s);
    }

    /**
     * Runs {@code threads} simultaneous enrolls of one learner. Asserts every outcome but one is {@code repeat} and
     * returns the other outcomes.
     */
    private static List<EnrollStatus> distinctOutcomes(CourseOfferingService svc, String id, int threads,
            EnrollStatus repeat) throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        try {
            CountDownLatch ready = new CountDownLatch(threads);
            CountDownLatch start = new CountDownLatch(1);
            List<Future<EnrollResult>> futures = new ArrayList<>();
            for (int i = 0; i < threads; i++) {
                futures.add(pool.submit(() -> {
                    ready.countDown();
                    start.await();
                    return svc.enroll(id);
                }));
            }
            assertTrue(ready.await(10, TimeUnit.SECONDS));
            start.countDown();
            List<EnrollStatus> others = new ArrayList<>();
            int repeats = 0;
            for (Future<EnrollResult> f : futures) {
                EnrollStatus st = f.get(10, TimeUnit.SECONDS).status();
                if (st == repeat) {
                    repeats++;
                } else {
                    others.add(st);
                }
            }
            assertEquals(threads - 1, repeats);
            return others;
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void concurrentEnrollAndDropKeepInvariantsAndNeverLeaveSeatOpenWhileEligibleWait() throws Exception {
        int threads = 40;
        CourseOfferingService svc = newService(5);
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

    // ---- Paginated waitlist and counts-only summary (H2-01): additive read methods, same tests on both stores ----

    /** Fills the default offering (capacity 2) with e1 and e2, then queues the given learners in this order. */
    private void fullOfferingWithQueue(String... queued) {
        eligible("e1", "e2");
        assertEquals(EnrollStatus.ENROLLED, service.enroll("e1").status());
        assertEquals(EnrollStatus.ENROLLED, service.enroll("e2").status());
        for (String id : queued) {
            eligible(id);
            assertEquals(EnrollStatus.WAITLISTED, service.enroll(id).status());
        }
    }

    /** A page read that must succeed. */
    private WaitlistPage page(long after, int limit) {
        WaitlistPage p = service.getWaitlistPage(after, limit);
        assertEquals(WaitlistPageStatus.OK, p.status(), "after " + after + ", limit " + limit);
        return p;
    }

    private static void assertInvalidPage(WaitlistPage p) {
        assertEquals(WaitlistPageStatus.INVALID_REQUEST, p.status());
        assertTrue(p.learnerIds().isEmpty(), "an invalid request lists nobody");
        assertTrue(p.nextAfter().isEmpty(), "an invalid request has no cursor");
    }

    /** Follows nextAfter from the head to the last page and returns every id read, in order. */
    protected static List<String> readAllPages(CourseOfferingService svc, int limit) {
        List<String> all = new ArrayList<>();
        long after = 0;
        for (int pages = 0; pages < 10_000; pages++) {
            WaitlistPage p = svc.getWaitlistPage(after, limit);
            assertEquals(WaitlistPageStatus.OK, p.status());
            assertTrue(p.learnerIds().size() <= limit, "page larger than its limit");
            all.addAll(p.learnerIds());
            if (p.nextAfter().isEmpty()) {
                return all;
            }
            assertEquals(limit, p.learnerIds().size(), "only a full page points to another");
            assertTrue(p.nextAfter().getAsLong() > after, "the cursor must move forward");
            after = p.nextAfter().getAsLong();
        }
        throw new AssertionError("paging did not reach a last page");
    }

    @Test
    void waitlistPagesListEveryWaitlistedLearnerOnceInFifoOrder() {
        fullOfferingWithQueue("w1", "w2", "w3", "w4", "w5");
        WaitlistPage first = page(0, 2);
        assertEquals(List.of("w1", "w2"), first.learnerIds());
        assertTrue(first.nextAfter().isPresent());
        WaitlistPage second = page(first.nextAfter().getAsLong(), 2);
        assertEquals(List.of("w3", "w4"), second.learnerIds());
        WaitlistPage last = page(second.nextAfter().getAsLong(), 2);
        assertEquals(List.of("w5"), last.learnerIds());
        assertTrue(last.nextAfter().isEmpty(), "no cursor on the last page");
        for (int limit : new int[] {1, 2, 3, 4, 5, 6, 100}) {
            assertEquals(List.of("w1", "w2", "w3", "w4", "w5"), readAllPages(service, limit), "limit " + limit);
        }
        assertEquals(service.getSnapshot().waitlistIds(), readAllPages(service, 2), "enrolled learners are never listed");
    }

    @Test
    void aPageThatEndsExactlyAtTheTailHasNoCursor() {
        fullOfferingWithQueue("w1", "w2", "w3", "w4");
        WaitlistPage first = page(0, 2);
        WaitlistPage second = page(first.nextAfter().getAsLong(), 2);
        assertEquals(List.of("w3", "w4"), second.learnerIds());
        assertTrue(second.nextAfter().isEmpty(), "no trailing empty page");
        WaitlistPage whole = page(0, 4);
        assertEquals(List.of("w1", "w2", "w3", "w4"), whole.learnerIds());
        assertTrue(whole.nextAfter().isEmpty());
    }

    @Test
    void pageLimitIsOneToOneHundredAndAfterIsNotNegative() {
        fullOfferingWithQueue("w1", "w2", "w3");
        OfferingSnapshot before = service.getSnapshot();
        for (int limit : new int[] {0, -1, 101, Integer.MIN_VALUE, Integer.MAX_VALUE}) {
            assertInvalidPage(service.getWaitlistPage(0, limit));
        }
        for (long after : new long[] {-1, Long.MIN_VALUE}) {
            assertInvalidPage(service.getWaitlistPage(after, 1));
            assertInvalidPage(service.getWaitlistPage(after, 0));
        }
        WaitlistPage one = page(0, 1);
        assertEquals(List.of("w1"), one.learnerIds());
        assertTrue(one.nextAfter().isPresent());
        WaitlistPage hundred = page(0, 100);
        assertEquals(List.of("w1", "w2", "w3"), hundred.learnerIds());
        assertTrue(hundred.nextAfter().isEmpty());
        assertEquals(before, service.getSnapshot(), "invalid page requests change nothing");
    }

    @Test
    void aFullPageOfOneHundredPointsToTheRest() {
        CourseOfferingService svc = newService(1);
        eligible("e");
        assertEquals(EnrollStatus.ENROLLED, svc.enroll("e").status());
        List<String> queued = new ArrayList<>();
        for (int i = 0; i < 101; i++) {
            String id = String.format("q%03d", i);
            eligible(id);
            assertEquals(EnrollStatus.WAITLISTED, svc.enroll(id).status());
            queued.add(id);
        }
        WaitlistPage first = svc.getWaitlistPage(0, 100);
        assertEquals(queued.subList(0, 100), first.learnerIds());
        assertTrue(first.nextAfter().isPresent());
        WaitlistPage rest = svc.getWaitlistPage(first.nextAfter().getAsLong(), 100);
        assertEquals(List.of("q100"), rest.learnerIds());
        assertTrue(rest.nextAfter().isEmpty());
        assertInvalidPage(svc.getWaitlistPage(0, 101));
    }

    @Test
    void anAfterPastTheEndGivesAnEmptyLastPage() {
        fullOfferingWithQueue("w1", "w2");
        WaitlistPage beyond = page(Long.MAX_VALUE, 10);
        assertEquals(List.of(), beyond.learnerIds());
        assertTrue(beyond.nextAfter().isEmpty());
        // A cursor whose followers have all left ends the listing too.
        WaitlistPage first = page(0, 1);
        assertEquals(DropStatus.REMOVED_FROM_WAITLIST, service.drop("w2").status());
        WaitlistPage next = page(first.nextAfter().getAsLong(), 1);
        assertEquals(List.of(), next.learnerIds());
        assertTrue(next.nextAfter().isEmpty());
    }

    @Test
    void anEmptyWaitlistGivesAnEmptyLastPage() {
        WaitlistPage nobody = page(0, 50);
        assertEquals(List.of(), nobody.learnerIds());
        assertTrue(nobody.nextAfter().isEmpty());
        eligible("e1", "e2");
        service.enroll("e1");
        service.enroll("e2");
        WaitlistPage enrolledOnly = page(0, 50);
        assertEquals(List.of(), enrolledOnly.learnerIds(), "enrolled learners are never listed");
        assertTrue(enrolledOnly.nextAfter().isEmpty());
    }

    @Test
    void aPromotionBetweenPagesNeitherRepeatsNorSkipsAnId() {
        fullOfferingWithQueue("w1", "w2", "w3", "w4", "w5");
        WaitlistPage first = page(0, 2);
        assertEquals(List.of("w1", "w2"), first.learnerIds());
        // w1 was already read (it is before the cursor) and is now promoted: the queue moves up, the cursor does not.
        assertEquals(Optional.of("w1"), service.drop("e1").promotedLearnerId());
        WaitlistPage second = page(first.nextAfter().getAsLong(), 2);
        assertEquals(List.of("w3", "w4"), second.learnerIds(), "w3 is not skipped and w2 is not repeated");
        WaitlistPage last = page(second.nextAfter().getAsLong(), 2);
        assertEquals(List.of("w5"), last.learnerIds());
        assertTrue(last.nextAfter().isEmpty());
        assertEquals(List.of("w2", "w3", "w4", "w5"), readAllPages(service, 2));
    }

    @Test
    void learnersWhoLeaveBetweenPagesDoNotShiftTheCursor() {
        fullOfferingWithQueue("w1", "w2", "w3", "w4", "w5", "w6");
        WaitlistPage first = page(0, 3);
        assertEquals(List.of("w1", "w2", "w3"), first.learnerIds());
        assertEquals(DropStatus.REMOVED_FROM_WAITLIST, service.drop("w2").status()); // before the cursor
        assertEquals(DropStatus.REMOVED_FROM_WAITLIST, service.drop("w3").status()); // the cursor's own learner
        assertEquals(DropStatus.REMOVED_FROM_WAITLIST, service.drop("w5").status()); // after the cursor
        WaitlistPage second = page(first.nextAfter().getAsLong(), 3);
        assertEquals(List.of("w4", "w6"), second.learnerIds());
        assertTrue(second.nextAfter().isEmpty());
        assertEquals(List.of("w1", "w4", "w6"), readAllPages(service, 1));
    }

    @Test
    void aLearnerRemovedFromTheDirectoryStaysListedInPlace() {
        fullOfferingWithQueue("w1", "w2", "w3");
        directory.removeLearner("w2");
        assertEquals(List.of("w1", "w2", "w3"), readAllPages(service, 2));
        assertEquals(Optional.of("w1"), service.drop("e1").promotedLearnerId());
        DropResult r = service.drop("e2");
        assertEquals(Optional.of("w3"), r.promotedLearnerId());
        assertEquals(List.of("w2"), r.skippedLearnerIds());
        assertEquals(List.of("w2"), readAllPages(service, 2));
    }

    @Test
    void aSkippedButRetainedLearnerKeepsItsPlaceInTheListing() {
        fullOfferingWithQueue("w1", "w2", "w3", "w4");
        WaitlistPage first = page(0, 1);
        assertEquals(List.of("w1"), first.learnerIds());
        directory.updateCompletedCourses("w1", Set.of()); // w1 loses eligibility while waiting
        DropResult r = service.drop("e1");
        assertEquals(Optional.of("w2"), r.promotedLearnerId());
        assertEquals(List.of("w1"), r.skippedLearnerIds());
        // The reader continues after w1; w2 has left the waitlist; nobody is skipped in the listing.
        WaitlistPage second = page(first.nextAfter().getAsLong(), 1);
        assertEquals(List.of("w3"), second.learnerIds());
        // A fresh listing still starts with the skipped learner, in its original place.
        assertEquals(List.of("w1", "w3", "w4"), readAllPages(service, 1));
        assertEquals(service.getSnapshot().waitlistIds(), readAllPages(service, 2));
    }

    @Test
    void aLearnerWhoLeavesAndRejoinsBetweenPagesIsListedAgainAtTheTail() {
        fullOfferingWithQueue("w1", "w2", "w3");
        WaitlistPage first = page(0, 2);
        assertEquals(List.of("w1", "w2"), first.learnerIds());
        assertEquals(DropStatus.REMOVED_FROM_WAITLIST, service.drop("w1").status());
        assertEquals(EnrollStatus.WAITLISTED, service.enroll("w1").status()); // a new registration at the tail
        WaitlistPage second = page(first.nextAfter().getAsLong(), 2);
        assertEquals(List.of("w3", "w1"), second.learnerIds());
        assertEquals(List.of("w2", "w3", "w1"), readAllPages(service, 2));
    }

    @Test
    void pageAndSummaryReadsNeverChangeState() {
        fullOfferingWithQueue("w1", "w2", "w3");
        directory.updateCompletedCourses("w1", Set.of());
        OfferingSnapshot before = service.getSnapshot();
        page(0, 1);
        page(0, 100);
        readAllPages(service, 1);
        assertInvalidPage(service.getWaitlistPage(-1, 0));
        assertInvalidPage(service.getWaitlistPage(0, 101));
        service.getSummary();
        service.getSummary();
        assertEquals(before, service.getSnapshot());
        // The next drop behaves as if no read had happened: w1 is skipped and keeps its place, w2 is promoted.
        DropResult r = service.drop("e1");
        assertEquals(Optional.of("w2"), r.promotedLearnerId());
        assertEquals(List.of("w1"), r.skippedLearnerIds());
        assertEquals(List.of("w1", "w3"), service.getSnapshot().waitlistIds());
    }

    @Test
    void summaryHasTheSnapshotCountsAndNoIds() {
        String offeringId = service.getSnapshot().offeringId();
        assertEquals(new OfferingSummary(offeringId, 2, 0, 0), service.getSummary());
        fullOfferingWithQueue("w1", "w2", "w3");
        OfferingSummary s = service.getSummary();
        OfferingSnapshot snap = service.getSnapshot();
        assertEquals(new OfferingSummary(snap.offeringId(), snap.capacity(), snap.enrolledIds().size(),
                snap.waitlistIds().size()), s);
        assertEquals(snap.availableSeats(), s.availableSeats());
        assertEquals(new OfferingSummary(offeringId, 2, 2, 3), s);
        service.drop("w2"); // leaves the waitlist, no promotion
        service.drop("e1"); // promotes w1
        assertEquals(new OfferingSummary(offeringId, 2, 2, 1), service.getSummary());
        service.drop("e2"); // promotes w3
        service.drop("w1"); // nobody left to promote: a seat stays open
        OfferingSummary open = service.getSummary();
        assertEquals(new OfferingSummary(offeringId, 2, 1, 0), open);
        assertEquals(1, open.availableSeats());
    }

    @Test
    void concurrentPromotionsNeverMakeAPagedReadRepeatSkipOrReorderAnId() throws Exception {
        CourseOfferingService svc = newService(5);
        List<String> seated = new ArrayList<>();
        List<String> queue = new ArrayList<>();
        for (int i = 0; i < 5; i++) {
            seated.add("s" + i);
        }
        for (int i = 0; i < 30; i++) {
            queue.add(String.format("w%02d", i));
        }
        for (String id : seated) {
            eligible(id);
            assertEquals(EnrollStatus.ENROLLED, svc.enroll(id).status());
        }
        for (String id : queue) {
            eligible(id);
            assertEquals(EnrollStatus.WAITLISTED, svc.enroll(id).status());
        }
        int readers = 4;
        ExecutorService pool = Executors.newFixedThreadPool(readers + 1);
        CountDownLatch ready = new CountDownLatch(readers + 1);
        CountDownLatch start = new CountDownLatch(1);
        AtomicBoolean dropsDone = new AtomicBoolean(false);
        try {
            // 15 promotions from the head while the readers page: drop the 5 seated learners, then w00 to w09 (each
            // promoted by then, so each drop promotes again). Nobody joins, so whoever waits at the end waited throughout.
            Future<?> dropper = pool.submit(() -> {
                ready.countDown();
                start.await();
                try {
                    for (String id : seated) {
                        assertEquals(DropStatus.DROPPED, svc.drop(id).status());
                    }
                    for (String id : queue.subList(0, 10)) {
                        assertEquals(DropStatus.DROPPED, svc.drop(id).status());
                    }
                } finally {
                    dropsDone.set(true);
                }
                return null;
            });
            List<Future<List<List<String>>>> reads = new ArrayList<>();
            for (int r = 0; r < readers; r++) {
                reads.add(pool.submit(() -> {
                    ready.countDown();
                    start.await();
                    List<List<String>> mine = new ArrayList<>();
                    boolean last;
                    do {
                        last = dropsDone.get(); // one more full read after the drops have finished
                        mine.add(readAllPages(svc, 3));
                    } while (!last && mine.size() < 200);
                    return mine;
                }));
            }
            assertTrue(ready.await(10, TimeUnit.SECONDS));
            start.countDown();
            dropper.get(60, TimeUnit.SECONDS);
            List<String> finalQueue = svc.getSnapshot().waitlistIds();
            assertEquals(queue.subList(15, 30), finalQueue);
            for (Future<List<List<String>>> f : reads) {
                for (List<String> read : f.get(60, TimeUnit.SECONDS)) {
                    int previous = -1;
                    for (String id : read) {
                        int joinedAt = queue.indexOf(id);
                        assertTrue(joinedAt > previous, "repeated, reordered or unknown id " + id + " in " + read);
                        previous = joinedAt;
                    }
                    assertTrue(read.containsAll(finalQueue), "a learner who waited throughout was skipped: " + read);
                }
            }
        } finally {
            pool.shutdownNow();
        }
        assertInvariants(svc.getSnapshot());
    }

    // ---- Seat refill (fillOpenSeats) ----

    @Test
    void fillWithNoOpenSeatChangesNothing() {
        eligible("a", "b", "c");
        service.enroll("a");
        service.enroll("b");
        service.enroll("c");
        OfferingSnapshot before = service.getSnapshot();
        PromotionResult r = service.fillOpenSeats();
        assertEquals(List.of(), r.promotedLearnerIds());
        assertEquals(List.of(), r.skippedLearnerIds());
        assertEquals(0, r.availableSeats());
        assertEquals(before, service.getSnapshot());
    }

    @Test
    void fillGivesAnOpenSeatToALearnerWhoBecameEligibleWhileWaiting() {
        eligible("a", "b", "w1");
        service.enroll("a");
        service.enroll("b");
        service.enroll("w1");
        directory.updateCompletedCourses("w1", Set.of()); // w1 loses the prerequisite while waiting
        assertEquals(DropStatus.DROPPED, service.drop("a").status()); // seat stays open: nobody eligible
        assertEquals(1, service.getSnapshot().availableSeats());

        directory.updateCompletedCourses("w1", Set.of(PREREQ)); // w1 qualifies again
        PromotionResult r = service.fillOpenSeats();
        assertEquals(List.of("w1"), r.promotedLearnerIds());
        assertEquals(0, r.availableSeats());
        OfferingSnapshot after = service.getSnapshot();
        assertEquals(List.of("b", "w1"), after.enrolledIds());
        assertEquals(List.of(), after.waitlistIds());
        assertInvariants(after);
    }

    @Test
    void fillSkipsAndRetainsIneligibleLearnersInQueueOrder() {
        CourseOfferingService svc = newService(1);
        eligible("seat", "x", "y", "z");
        svc.enroll("seat");
        svc.enroll("x");
        svc.enroll("y");
        svc.enroll("z");
        directory.updateCompletedCourses("x", Set.of());
        directory.updateCompletedCourses("y", Set.of());
        directory.updateCompletedCourses("z", Set.of());
        svc.drop("seat"); // nobody eligible: the seat stays open
        directory.updateCompletedCourses("y", Set.of(PREREQ));

        PromotionResult r = svc.fillOpenSeats();
        assertEquals(List.of("y"), r.promotedLearnerIds());
        assertEquals(List.of("x"), r.skippedLearnerIds(), "scan stops when no seat is open");
        assertEquals(List.of("x", "z"), svc.getSnapshot().waitlistIds());
        assertInvariants(svc.getSnapshot());
    }

    @Test
    void fillWithNobodyEligibleKeepsTheSeatOpenAndTheQueueUnchanged() {
        CourseOfferingService svc = newService(1);
        eligible("seat", "x");
        svc.enroll("seat");
        svc.enroll("x");
        directory.updateCompletedCourses("x", Set.of());
        svc.drop("seat");
        PromotionResult r = svc.fillOpenSeats();
        assertEquals(List.of(), r.promotedLearnerIds());
        assertEquals(List.of("x"), r.skippedLearnerIds());
        assertEquals(1, r.availableSeats());
        assertEquals(List.of("x"), svc.getSnapshot().waitlistIds());
    }

    // ---- Capacity change ----

    @Test
    void capacityIncreaseFillsTheNewSeatsInQueueOrder() {
        eligible("a", "b", "w1", "w2", "w3");
        for (String id : List.of("a", "b", "w1", "w2", "w3")) {
            service.enroll(id);
        }
        CapacityResult r = service.changeCapacity(4);
        assertEquals(CapacityStatus.CHANGED, r.status());
        assertEquals(4, r.capacity());
        assertEquals(List.of("w1", "w2"), r.promotedLearnerIds());
        OfferingSnapshot s = service.getSnapshot();
        assertEquals(4, s.capacity());
        assertEquals(List.of("a", "b", "w1", "w2"), s.enrolledIds());
        assertEquals(List.of("w3"), s.waitlistIds());
        assertEquals(4, service.getSummary().capacity());
        assertInvariants(s);
    }

    @Test
    void capacityIncreaseSkipsAndRetainsIneligibleLearners() {
        eligible("a", "b", "w1", "w2");
        for (String id : List.of("a", "b", "w1", "w2")) {
            service.enroll(id);
        }
        directory.updateCompletedCourses("w1", Set.of());
        CapacityResult r = service.changeCapacity(3);
        assertEquals(List.of("w2"), r.promotedLearnerIds());
        assertEquals(List.of("w1"), r.skippedLearnerIds());
        assertEquals(List.of("w1"), service.getSnapshot().waitlistIds());
    }

    @Test
    void capacityDecreaseDownToTheEnrolledCountIsAllowed() {
        CourseOfferingService svc = newService(5);
        eligible("a", "b");
        svc.enroll("a");
        svc.enroll("b");
        CapacityResult r = svc.changeCapacity(2);
        assertEquals(CapacityStatus.CHANGED, r.status());
        assertEquals(2, svc.getSnapshot().capacity());
        eligible("c");
        assertEquals(EnrollStatus.WAITLISTED, svc.enroll("c").status(), "the smaller capacity is used at once");
    }

    @Test
    void capacityDecreaseBelowTheEnrolledCountIsRefusedAndChangesNothing() {
        eligible("a", "b");
        service.enroll("a");
        service.enroll("b");
        OfferingSnapshot before = service.getSnapshot();
        CapacityResult r = service.changeCapacity(1);
        assertEquals(CapacityStatus.BELOW_ENROLLED, r.status());
        assertEquals(2, r.capacity());
        assertEquals(before, service.getSnapshot());
    }

    @Test
    void theSameCapacityIsUnchanged() {
        CapacityResult r = service.changeCapacity(2);
        assertEquals(CapacityStatus.UNCHANGED, r.status());
        assertEquals(2, r.capacity());
    }

    @Test
    void capacityOutOfRangeIsAnInvalidRequest() {
        OfferingSnapshot before = service.getSnapshot();
        for (int bad : new int[] {0, -1, CapacityResult.MAX_CAPACITY + 1, Integer.MIN_VALUE, Integer.MAX_VALUE}) {
            CapacityResult r = service.changeCapacity(bad);
            assertEquals(CapacityStatus.INVALID_REQUEST, r.status(), "capacity " + bad);
            assertEquals(CapacityResult.RANGE_RULE, r.reason());
        }
        assertEquals(CapacityStatus.CHANGED, service.changeCapacity(CapacityResult.MAX_CAPACITY).status());
        assertEquals(before.enrolledIds(), service.getSnapshot().enrolledIds());
    }

    @Test
    void concurrentEnrollsAndACapacityIncreaseNeverOverfill() throws Exception {
        CourseOfferingService svc = newService(2);
        int learners = 20;
        for (int i = 0; i < learners; i++) {
            eligible("c" + i);
        }
        ExecutorService pool = Executors.newFixedThreadPool(learners + 1);
        CountDownLatch ready = new CountDownLatch(learners + 1);
        CountDownLatch start = new CountDownLatch(1);
        try {
            List<Future<?>> jobs = new ArrayList<>();
            for (int i = 0; i < learners; i++) {
                String id = "c" + i;
                jobs.add(pool.submit(() -> {
                    ready.countDown();
                    start.await();
                    return svc.enroll(id);
                }));
            }
            jobs.add(pool.submit(() -> {
                ready.countDown();
                start.await();
                return svc.changeCapacity(10);
            }));
            assertTrue(ready.await(10, TimeUnit.SECONDS));
            start.countDown();
            for (Future<?> job : jobs) {
                job.get(30, TimeUnit.SECONDS);
            }
        } finally {
            pool.shutdownNow();
        }
        OfferingSnapshot s = svc.getSnapshot();
        assertEquals(10, s.capacity());
        assertEquals(10, s.enrolledIds().size(), "every seat of the new capacity is taken");
        assertEquals(learners - 10, s.waitlistIds().size());
        assertInvariants(s);
    }
}
