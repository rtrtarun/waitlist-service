package com.assessment.waitlist.model;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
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
}
