package com.assessment.waitlist.model;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.junit.jupiter.api.Test;

class ModelRecordsTest {

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = {"", "   ", " a", "a ", "\ta"})
    void learnerRejectsBadIds(String id) {
        assertThrows(IllegalArgumentException.class, () -> new Learner(id, Set.of()));
    }

    @Test
    void learnerRejectsNullCourseSetAndBadCourseIds() {
        assertThrows(IllegalArgumentException.class, () -> new Learner("a", null));
        Set<String> withNull = new HashSet<>();
        withNull.add(null);
        assertThrows(IllegalArgumentException.class, () -> new Learner("a", withNull));
        assertThrows(IllegalArgumentException.class, () -> new Learner("a", Set.of(" ")));
    }

    @Test
    void learnerCopiesCoursesDefensivelyAndExposesUnmodifiableSet() {
        Set<String> input = new HashSet<>(Set.of("CS101"));
        Learner l = new Learner("a", input);
        input.add("CS102");
        assertEquals(Set.of("CS101"), l.completedCourses());
        assertThrows(UnsupportedOperationException.class, () -> l.completedCourses().add("x"));
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = {"", "  ", " CS201", "CS201 "})
    void offeringConfigRejectsBadIds(String id) {
        assertThrows(IllegalArgumentException.class, () -> new OfferingConfig(id, 1, Set.of()));
    }

    @ParameterizedTest
    @ValueSource(ints = {0, -1, Integer.MIN_VALUE})
    void offeringConfigRejectsNonPositiveCapacity(int capacity) {
        assertThrows(IllegalArgumentException.class, () -> new OfferingConfig("CS201", capacity, Set.of()));
    }

    @Test
    void offeringConfigRejectsNullPrerequisiteSetAndBadItems() {
        assertThrows(IllegalArgumentException.class, () -> new OfferingConfig("CS201", 1, null));
        Set<String> withNull = new HashSet<>();
        withNull.add(null);
        assertThrows(IllegalArgumentException.class, () -> new OfferingConfig("CS201", 1, withNull));
        assertThrows(IllegalArgumentException.class, () -> new OfferingConfig("CS201", 1, Set.of("")));
    }

    @Test
    void offeringConfigCopiesPrerequisitesDefensively() {
        Set<String> input = new HashSet<>(Set.of("CS101"));
        OfferingConfig c = new OfferingConfig("CS201", 2, input);
        input.add("CS102");
        assertEquals(Set.of("CS101"), c.prerequisites());
        assertThrows(UnsupportedOperationException.class, () -> c.prerequisites().add("x"));
    }

    @Test
    void snapshotCopiesListsDefensivelyAndReturnsUnmodifiableLists() {
        List<String> enrolled = new ArrayList<>(List.of("a"));
        List<String> waitlist = new ArrayList<>(List.of("b"));
        OfferingSnapshot s = new OfferingSnapshot("CS201", 2, enrolled, waitlist, 1);
        enrolled.add("c");
        waitlist.clear();
        assertEquals(List.of("a"), s.enrolledIds());
        assertEquals(List.of("b"), s.waitlistIds());
        assertThrows(UnsupportedOperationException.class, () -> s.enrolledIds().add("x"));
        assertThrows(UnsupportedOperationException.class, () -> s.waitlistIds().add("x"));
    }

    @Test
    void snapshotRejectsNullLists() {
        assertThrows(NullPointerException.class, () -> new OfferingSnapshot("CS201", 1, null, List.of(), 1));
        assertThrows(NullPointerException.class, () -> new OfferingSnapshot("CS201", 1, List.of(), null, 1));
    }

    @Test
    void enrollResultNormalizesNullsAndCopiesDefensively() {
        assertThrows(NullPointerException.class, () -> new EnrollResult(null, "a", Optional.empty(), Set.of(), ""));
        EnrollResult r = new EnrollResult(EnrollStatus.ENROLLED, null, null, null, null);
        assertEquals("", r.learnerId());
        assertEquals(Optional.empty(), r.waitlistPosition());
        assertTrue(r.missingPrerequisites().isEmpty());
        assertEquals("", r.reason());

        Set<String> missing = new HashSet<>(Set.of("CS101"));
        EnrollResult m = new EnrollResult(EnrollStatus.PREREQUISITE_NOT_MET, "a", Optional.empty(), missing, "r");
        missing.add("CS102");
        assertEquals(Set.of("CS101"), m.missingPrerequisites());
        assertThrows(UnsupportedOperationException.class, () -> m.missingPrerequisites().add("x"));
    }

    @Test
    void dropResultNormalizesNullsAndCopiesDefensively() {
        assertThrows(NullPointerException.class, () -> new DropResult(null, "a", Optional.empty(), List.of(), ""));
        DropResult r = new DropResult(DropStatus.DROPPED, null, null, null, null);
        assertEquals("", r.learnerId());
        assertEquals(Optional.empty(), r.promotedLearnerId());
        assertTrue(r.skippedLearnerIds().isEmpty());
        assertEquals("", r.reason());

        List<String> skipped = new ArrayList<>(List.of("x"));
        DropResult d = new DropResult(DropStatus.DROPPED, "a", Optional.of("b"), skipped, "r");
        skipped.add("y");
        assertEquals(List.of("x"), d.skippedLearnerIds());
        assertThrows(UnsupportedOperationException.class, () -> d.skippedLearnerIds().add("z"));
    }

    // ---- H2-01 ----

    @Test
    void waitlistPageCopiesIdsDefensivelyAndNormalizesANullCursor() {
        List<String> ids = new ArrayList<>(List.of("a", "b"));
        WaitlistPage p = WaitlistPage.of(ids, OptionalLong.of(7));
        ids.add("c");
        assertEquals(List.of("a", "b"), p.learnerIds());
        assertThrows(UnsupportedOperationException.class, () -> p.learnerIds().add("x"));
        assertEquals(OptionalLong.empty(), new WaitlistPage(WaitlistPageStatus.OK, List.of(), null).nextAfter());
        assertThrows(NullPointerException.class, () -> new WaitlistPage(null, List.of(), OptionalLong.empty()));
        assertThrows(NullPointerException.class, () -> WaitlistPage.of(null, OptionalLong.empty()));
    }

    @Test
    void waitlistPageCursorNeedsIdsAndAPositiveKey() {
        assertThrows(IllegalArgumentException.class, () -> WaitlistPage.of(List.of(), OptionalLong.of(1)));
        assertThrows(IllegalArgumentException.class, () -> WaitlistPage.of(List.of("a"), OptionalLong.of(0)));
        assertThrows(IllegalArgumentException.class, () -> WaitlistPage.of(List.of("a"), OptionalLong.of(-5)));
        assertEquals(1, WaitlistPage.of(List.of("a"), OptionalLong.of(1)).nextAfter().getAsLong());
    }

    @Test
    void anInvalidRequestPageCarriesNothing() {
        WaitlistPage invalid = WaitlistPage.invalidRequest();
        assertEquals(WaitlistPageStatus.INVALID_REQUEST, invalid.status());
        assertTrue(invalid.learnerIds().isEmpty());
        assertEquals(OptionalLong.empty(), invalid.nextAfter());
        assertThrows(IllegalArgumentException.class,
                () -> new WaitlistPage(WaitlistPageStatus.INVALID_REQUEST, List.of("a"), OptionalLong.empty()));
        assertThrows(IllegalArgumentException.class,
                () -> new WaitlistPage(WaitlistPageStatus.INVALID_REQUEST, List.of("a"), OptionalLong.of(3)));
    }

    @Test
    void validPageRequestsAreAfterZeroOrMoreAndLimitOneToOneHundred() {
        assertTrue(WaitlistPage.isValidRequest(0, 1));
        assertTrue(WaitlistPage.isValidRequest(0, WaitlistPage.MAX_LIMIT));
        assertTrue(WaitlistPage.isValidRequest(Long.MAX_VALUE, 50));
        assertEquals(100, WaitlistPage.MAX_LIMIT);
        assertFalse(WaitlistPage.isValidRequest(0, 0));
        assertFalse(WaitlistPage.isValidRequest(0, 101));
        assertFalse(WaitlistPage.isValidRequest(0, -1));
        assertFalse(WaitlistPage.isValidRequest(-1, 50));
        assertFalse(WaitlistPage.isValidRequest(Long.MIN_VALUE, Integer.MAX_VALUE));
    }

    @Test
    void summaryDerivesFreeSeatsAndRejectsImpossibleCounts() {
        OfferingSummary s = new OfferingSummary("CS201", 3, 2, 9);
        assertEquals(1, s.availableSeats());
        assertThrows(NullPointerException.class, () -> new OfferingSummary(null, 1, 0, 0));
        assertThrows(IllegalArgumentException.class, () -> new OfferingSummary("CS201", 0, 0, 0));
        assertThrows(IllegalArgumentException.class, () -> new OfferingSummary("CS201", 1, -1, 0));
        assertThrows(IllegalArgumentException.class, () -> new OfferingSummary("CS201", 1, 0, -1));
    }
}
