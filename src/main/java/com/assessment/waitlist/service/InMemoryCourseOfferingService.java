package com.assessment.waitlist.service;

import com.assessment.waitlist.api.CourseOfferingService;
import com.assessment.waitlist.api.LearnerDirectory;
import com.assessment.waitlist.api.StoreReadiness;
import com.assessment.waitlist.model.DropResult;
import com.assessment.waitlist.model.DropStatus;
import com.assessment.waitlist.model.EnrollResult;
import com.assessment.waitlist.model.EnrollStatus;
import com.assessment.waitlist.model.Learner;
import com.assessment.waitlist.model.OfferingConfig;
import com.assessment.waitlist.model.OfferingSnapshot;
import com.assessment.waitlist.model.OfferingSummary;
import com.assessment.waitlist.model.RegistrationState;
import com.assessment.waitlist.model.RegistrationStatus;
import com.assessment.waitlist.model.WaitlistPage;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalLong;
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
public class InMemoryCourseOfferingService implements CourseOfferingService, StoreReadiness {
    private static final System.Logger LOG = System.getLogger(InMemoryCourseOfferingService.class.getName());

    private final OfferingConfig config;
    private final LearnerDirectory learnerDirectory;
    private final ReentrantLock lock = new ReentrantLock();
    private final SequencedSet<String> enrolled = new LinkedHashSet<>();
    private final SequencedSet<String> waitlist = new LinkedHashSet<>();
    /**
     * Queue key of every waitlisted learner (H2-01), the in-memory counterpart of PostgreSQL's {@code queue_seq}: its
     * join number, assigned when it joins the tail and kept until it leaves, so a page cursor does not shift when a
     * learner ahead of it leaves. Same lock as {@link #waitlist}; holds exactly the waitlisted ids.
     */
    private final Map<String, Long> queueKeys = new HashMap<>();
    private long lastQueueKey; // guarded by lock; the first learner to join gets 1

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
            queueKeys.put(learnerId, ++lastQueueKey);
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
        List<String> lookupFailures = new ArrayList<>(); // exception class names, logged after the lock is released
        DropResult result;
        lock.lock();
        try {
            if (enrolled.remove(learnerId)) {
                result = promoteAfterDrop(learnerId, lookupFailures);
            } else if (waitlist.remove(learnerId)) {
                queueKeys.remove(learnerId);
                result = new DropResult(DropStatus.REMOVED_FROM_WAITLIST, learnerId, Optional.empty(), List.of(),
                        "Removed from waitlist; no seat opened.");
            } else {
                result = new DropResult(DropStatus.NOT_ENROLLED, learnerId, Optional.empty(), List.of(),
                        "Learner is neither enrolled nor waitlisted.");
            }
        } finally {
            lock.unlock();
        }
        logPromotion(result, lookupFailures);
        return result;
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

    /**
     * Walks the waitlist from the head under the lock, skipping ids whose queue key is not above {@code after}, and
     * reads one id past the page to know whether another page follows. O(position of the cursor + limit).
     */
    @Override
    public WaitlistPage getWaitlistPage(long after, int limit) {
        if (!WaitlistPage.isValidRequest(after, limit)) {
            return WaitlistPage.invalidRequest();
        }
        lock.lock();
        try {
            List<String> ids = new ArrayList<>(Math.min(limit, waitlist.size()));
            long lastKey = 0;
            for (String id : waitlist) {
                long key = queueKeys.get(id);
                if (key <= after) {
                    continue;
                }
                if (ids.size() == limit) {
                    return WaitlistPage.of(ids, OptionalLong.of(lastKey)); // someone waits behind this page
                }
                ids.add(id);
                lastKey = key;
            }
            return WaitlistPage.of(ids, OptionalLong.empty());
        } finally {
            lock.unlock();
        }
    }

    @Override
    public OfferingSummary getSummary() {
        lock.lock();
        try {
            return new OfferingSummary(config.offeringId(), config.capacity(), enrolled.size(), waitlist.size());
        } finally {
            lock.unlock();
        }
    }

    @Override
    public RegistrationStatus statusOf(String learnerId) {
        if (!isValidId(learnerId)) {
            return new RegistrationStatus(learnerId, RegistrationState.INVALID_REQUEST, Optional.empty());
        }
        lock.lock();
        try {
            if (enrolled.contains(learnerId)) {
                return new RegistrationStatus(learnerId, RegistrationState.ENROLLED, Optional.empty());
            }
            if (waitlist.contains(learnerId)) {
                return new RegistrationStatus(learnerId, RegistrationState.WAITLISTED,
                        Optional.of(positionOf(learnerId)));
            }
            return new RegistrationStatus(learnerId, RegistrationState.NOT_PRESENT, Optional.empty());
        } finally {
            lock.unlock();
        }
    }

    /** State lives in this process, so the store is always ready. */
    @Override
    public boolean isReady() {
        return true;
    }

    /** Caller must hold the lock. Promotes the earliest eligible waitlisted learner, skipping and retaining others. */
    private DropResult promoteAfterDrop(String droppedId, List<String> lookupFailures) {
        List<String> skipped = new ArrayList<>();
        Optional<String> promoted = Optional.empty();
        Iterator<String> it = waitlist.iterator();
        while (it.hasNext()) {
            String candidateId = it.next();
            if (isEligibleCandidate(candidateId, lookupFailures)) {
                it.remove();
                queueKeys.remove(candidateId);
                enrolled.add(candidateId);
                promoted = Optional.of(candidateId);
                break;
            }
            skipped.add(candidateId);
        }
        String reason = promoted.isPresent()
                ? "Dropped; promoted " + promoted.get() + "."
                : "Dropped; no eligible waitlisted learner to promote.";
        return new DropResult(DropStatus.DROPPED, droppedId, promoted, skipped, reason);
    }

    /**
     * Logs after the lock is released, so no logging happens while it is held. Learner ids are caller-controlled
     * and this package must not depend on {@code security} (test-strategy 6.6), so no id is logged here: counts
     * and exception class names only (rules 5 and 6 of the implementation handbook).
     */
    private void logPromotion(DropResult result, List<String> lookupFailures) {
        for (String failure : lookupFailures) {
            LOG.log(System.Logger.Level.WARNING,
                    "Offering {0}: directory lookup failed for a waitlisted learner ({1}); skipping",
                    config.offeringId(), failure);
        }
        if (result.status() == DropStatus.DROPPED && result.promotedLearnerId().isPresent()) {
            LOG.log(System.Logger.Level.DEBUG, "Offering {0}: a learner dropped, another promoted, {1} skipped",
                    config.offeringId(), result.skippedLearnerIds().size());
        }
    }

    /**
     * Caller must hold the lock. A directory failure for one candidate must not lose the freed seat or
     * abort promotion, so it is treated as "not eligible right now" (skip-and-retain); the exception class
     * name is recorded in {@code lookupFailures} for logging after the lock is released.
     */
    private boolean isEligibleCandidate(String candidateId, List<String> lookupFailures) {
        try {
            return learnerDirectory.findLearner(candidateId)
                    .map(learner -> learner.completedCourses().containsAll(config.prerequisites()))
                    .orElse(false);
        } catch (RuntimeException e) {
            lookupFailures.add(e.getClass().getName());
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
