package com.assessment.waitlist.service;

import com.assessment.waitlist.api.CourseOfferingService;
import com.assessment.waitlist.api.LearnerDirectory;
import com.assessment.waitlist.model.DropResult;
import com.assessment.waitlist.model.DropStatus;
import com.assessment.waitlist.model.EnrollResult;
import com.assessment.waitlist.model.EnrollStatus;
import com.assessment.waitlist.model.Learner;
import com.assessment.waitlist.model.OfferingConfig;
import com.assessment.waitlist.model.OfferingSnapshot;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.SequencedSet;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Single-offering enrollment service. All capacity, prerequisite, FIFO and promotion
 * logic lives here, guarded by one lock so check-then-act sequences are atomic.
 *
 * Policy: ineligible learners are rejected on enroll; at promotion time an ineligible
 * waitlisted learner is skipped but retains their position.
 */
public class InMemoryCourseOfferingService implements CourseOfferingService {
    private static final System.Logger LOG = System.getLogger(InMemoryCourseOfferingService.class.getName());

    private final OfferingConfig config;
    private final LearnerDirectory learnerDirectory;
    private final ReentrantLock lock = new ReentrantLock();
    private final SequencedSet<String> enrolled = new LinkedHashSet<>();
    private final SequencedSet<String> waitlist = new LinkedHashSet<>();

    public InMemoryCourseOfferingService(OfferingConfig config, LearnerDirectory learnerDirectory) {
        this.config = Objects.requireNonNull(config, "config must not be null");
        this.learnerDirectory = Objects.requireNonNull(learnerDirectory, "learnerDirectory must not be null");
    }

    @Override
    public EnrollResult enroll(String learnerId) {
        if (!isValidId(learnerId)) {
            return new EnrollResult(EnrollStatus.INVALID_REQUEST, learnerId, Optional.empty(), Set.of(),
                    "learnerId must be non-blank with no leading/trailing whitespace.");
        }
        lock.lock();
        try {
            if (enrolled.contains(learnerId)) {
                return new EnrollResult(EnrollStatus.ALREADY_ENROLLED, learnerId, Optional.empty(), Set.of(),
                        "Learner is already enrolled.");
            }
            if (waitlist.contains(learnerId)) {
                return new EnrollResult(EnrollStatus.ALREADY_WAITLISTED, learnerId,
                        Optional.of(positionOf(learnerId)), Set.of(), "Learner is already on the waitlist.");
            }
            Optional<Learner> found = learnerDirectory.findLearner(learnerId);
            if (found.isEmpty()) {
                return new EnrollResult(EnrollStatus.LEARNER_NOT_FOUND, learnerId, Optional.empty(), Set.of(),
                        "Learner is not registered.");
            }
            Set<String> missing = missingPrerequisites(found.get());
            if (!missing.isEmpty()) {
                return new EnrollResult(EnrollStatus.PREREQUISITE_NOT_MET, learnerId, Optional.empty(), missing,
                        "Missing prerequisites: " + missing);
            }
            if (enrolled.size() < config.capacity()) {
                enrolled.add(learnerId);
                return new EnrollResult(EnrollStatus.ENROLLED, learnerId, Optional.empty(), Set.of(), "Enrolled.");
            }
            waitlist.add(learnerId);
            return new EnrollResult(EnrollStatus.WAITLISTED, learnerId, Optional.of(waitlist.size()), Set.of(),
                    "Offering is full; added to waitlist.");
        } finally {
            lock.unlock();
        }
    }

    @Override
    public DropResult drop(String learnerId) {
        if (!isValidId(learnerId)) {
            return new DropResult(DropStatus.INVALID_REQUEST, learnerId, Optional.empty(), List.of(),
                    "learnerId must be non-blank with no leading/trailing whitespace.");
        }
        lock.lock();
        try {
            if (enrolled.remove(learnerId)) {
                return promoteAfterDrop(learnerId);
            }
            if (waitlist.remove(learnerId)) {
                return new DropResult(DropStatus.REMOVED_FROM_WAITLIST, learnerId, Optional.empty(), List.of(),
                        "Removed from waitlist; no seat opened.");
            }
            return new DropResult(DropStatus.NOT_ENROLLED, learnerId, Optional.empty(), List.of(),
                    "Learner is neither enrolled nor waitlisted.");
        } finally {
            lock.unlock();
        }
    }

    @Override
    public OfferingSnapshot getSnapshot() {
        lock.lock();
        try {
            return new OfferingSnapshot(config.offeringId(), config.capacity(),
                    new ArrayList<>(enrolled), new ArrayList<>(waitlist),
                    config.capacity() - enrolled.size());
        } finally {
            lock.unlock();
        }
    }

    /** Caller must hold the lock. Promotes the earliest eligible waitlisted learner, skipping and retaining others. */
    private DropResult promoteAfterDrop(String droppedId) {
        List<String> skipped = new ArrayList<>();
        Optional<String> promoted = Optional.empty();
        Iterator<String> it = waitlist.iterator();
        while (it.hasNext()) {
            String candidateId = it.next();
            if (isEligibleCandidate(candidateId)) {
                it.remove();
                enrolled.add(candidateId);
                promoted = Optional.of(candidateId);
                break;
            }
            skipped.add(candidateId);
        }
        promoted.ifPresent(id -> LOG.log(System.Logger.Level.DEBUG,
                "Offering {0}: {1} dropped, {2} promoted, {3} skipped",
                config.offeringId(), droppedId, id, skipped.size()));
        String reason = promoted.isPresent()
                ? "Dropped; promoted " + promoted.get() + "."
                : "Dropped; no eligible waitlisted learner to promote.";
        return new DropResult(DropStatus.DROPPED, droppedId, promoted, skipped, reason);
    }

    /**
     * Caller must hold the lock. A directory failure for one candidate must not lose the freed seat or
     * abort promotion, so it is treated as "not eligible right now" (skip-and-retain) and logged.
     */
    private boolean isEligibleCandidate(String candidateId) {
        try {
            return learnerDirectory.findLearner(candidateId)
                    .map(learner -> learner.completedCourses().containsAll(config.prerequisites()))
                    .orElse(false);
        } catch (RuntimeException e) {
            LOG.log(System.Logger.Level.WARNING,
                    "Offering " + config.offeringId() + ": directory lookup failed for waitlisted learner; skipping", e);
            return false;
        }
    }

    private Set<String> missingPrerequisites(Learner learner) {
        Set<String> missing = new TreeSet<>(config.prerequisites());
        missing.removeAll(learner.completedCourses());
        return missing;
    }

    /** Caller must hold the lock. 1-based position. */
    private int positionOf(String learnerId) {
        int pos = 1;
        for (String id : waitlist) {
            if (id.equals(learnerId)) {
                return pos;
            }
            pos++;
        }
        throw new IllegalStateException("Learner not on waitlist: " + learnerId);
    }

    private static boolean isValidId(String id) {
        return id != null && !id.isBlank() && id.equals(id.strip());
    }
}
