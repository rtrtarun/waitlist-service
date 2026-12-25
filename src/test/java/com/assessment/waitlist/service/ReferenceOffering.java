package com.assessment.waitlist.service;

import com.assessment.waitlist.model.DropResult;
import com.assessment.waitlist.model.DropStatus;
import com.assessment.waitlist.model.EnrollResult;
import com.assessment.waitlist.model.EnrollStatus;
import com.assessment.waitlist.model.OfferingSnapshot;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;

/**
 * Test oracle for the property tests (test-strategy 6.2): the design-spec rules (sections 2, 3 and 4.2) written
 * in the most obvious way, with plain lists, no lock and no optimisation. It models the learner directory too, so a
 * property can replay directory changes on both sides. Not thread-safe; one instance per generated scenario.
 */
final class ReferenceOffering {
    private final String offeringId;
    private final int capacity;
    private final Set<String> prerequisites;
    private final Map<String, Set<String>> completedCourses = new HashMap<>();
    private final List<String> enrolled = new ArrayList<>();
    private final List<String> waitlist = new ArrayList<>();

    ReferenceOffering(String offeringId, int capacity, Set<String> prerequisites) {
        this.offeringId = offeringId;
        this.capacity = capacity;
        this.prerequisites = Set.copyOf(prerequisites);
    }

    // ---- learner directory ----

    void registerLearner(String learnerId, Set<String> courses) {
        completedCourses.put(learnerId, Set.copyOf(courses));
    }

    boolean isRegistered(String learnerId) {
        return completedCourses.containsKey(learnerId);
    }

    void updateCompletedCourses(String learnerId, Set<String> courses) {
        if (!isRegistered(learnerId)) {
            throw new IllegalArgumentException("not registered");
        }
        completedCourses.put(learnerId, Set.copyOf(courses));
    }

    boolean removeLearner(String learnerId) {
        return completedCourses.remove(learnerId) != null;
    }

    // ---- offering ----

    EnrollResult enroll(String learnerId) {
        if (!isValidId(learnerId)) {
            return enrollResult(EnrollStatus.INVALID_REQUEST, learnerId, Optional.empty(), Set.of());
        }
        if (enrolled.contains(learnerId)) {
            return enrollResult(EnrollStatus.ALREADY_ENROLLED, learnerId, Optional.empty(), Set.of());
        }
        if (waitlist.contains(learnerId)) {
            return enrollResult(EnrollStatus.ALREADY_WAITLISTED, learnerId,
                    Optional.of(waitlist.indexOf(learnerId) + 1), Set.of());
        }
        if (!isRegistered(learnerId)) {
            return enrollResult(EnrollStatus.LEARNER_NOT_FOUND, learnerId, Optional.empty(), Set.of());
        }
        Set<String> missing = new TreeSet<>(prerequisites);
        missing.removeAll(completedCourses.get(learnerId));
        if (!missing.isEmpty()) {
            return enrollResult(EnrollStatus.PREREQUISITE_NOT_MET, learnerId, Optional.empty(), missing);
        }
        if (enrolled.size() < capacity) {
            enrolled.add(learnerId);
            return enrollResult(EnrollStatus.ENROLLED, learnerId, Optional.empty(), Set.of());
        }
        waitlist.add(learnerId);
        return enrollResult(EnrollStatus.WAITLISTED, learnerId, Optional.of(waitlist.size()), Set.of());
    }

    DropResult drop(String learnerId) {
        if (!isValidId(learnerId)) {
            return dropResult(DropStatus.INVALID_REQUEST, learnerId, Optional.empty(), List.of());
        }
        if (enrolled.remove(learnerId)) {
            List<String> skipped = new ArrayList<>();
            for (String candidate : waitlist) {
                if (isEligible(candidate)) {
                    waitlist.remove(candidate);
                    enrolled.add(candidate);
                    return dropResult(DropStatus.DROPPED, learnerId, Optional.of(candidate), skipped);
                }
                skipped.add(candidate); // skip-and-retain: stays exactly where it is
            }
            return dropResult(DropStatus.DROPPED, learnerId, Optional.empty(), skipped);
        }
        if (waitlist.remove(learnerId)) {
            return dropResult(DropStatus.REMOVED_FROM_WAITLIST, learnerId, Optional.empty(), List.of());
        }
        return dropResult(DropStatus.NOT_ENROLLED, learnerId, Optional.empty(), List.of());
    }

    OfferingSnapshot snapshot() {
        return new OfferingSnapshot(offeringId, capacity, enrolled, waitlist, capacity - enrolled.size());
    }

    /** Live eligibility: registered now and has completed every prerequisite. A removed learner is ineligible. */
    private boolean isEligible(String learnerId) {
        return isRegistered(learnerId) && completedCourses.get(learnerId).containsAll(prerequisites);
    }

    private static boolean isValidId(String id) {
        // written out independently of LearnerIds: no control character, and no Unicode space at either end
        return id != null && !id.isEmpty() && !id.matches("(?s).*\\p{Cc}.*")
                && !id.matches("(?s)^[\\p{Z}\\s].*") && !id.matches("(?s).*[\\p{Z}\\s]$");
    }

    private static EnrollResult enrollResult(EnrollStatus status, String learnerId, Optional<Integer> position,
            Set<String> missing) {
        return new EnrollResult(status, learnerId, position, missing, "");
    }

    private static DropResult dropResult(DropStatus status, String learnerId, Optional<String> promoted,
            List<String> skipped) {
        return new DropResult(status, learnerId, promoted, skipped, "");
    }
}
