package com.assessment.waitlist.service;

import com.assessment.waitlist.api.IdempotentOfferingService;
import com.assessment.waitlist.api.LearnerDirectory;
import com.assessment.waitlist.api.StoreReadiness;
import com.assessment.waitlist.model.CapacityResult;
import com.assessment.waitlist.model.CapacityStatus;
import com.assessment.waitlist.model.DropResult;
import com.assessment.waitlist.model.DropStatus;
import com.assessment.waitlist.model.EnrollResult;
import com.assessment.waitlist.model.EnrollStatus;
import com.assessment.waitlist.model.IdempotencyContext;
import com.assessment.waitlist.model.IdempotentOutcome;
import com.assessment.waitlist.model.Learner;
import com.assessment.waitlist.model.LearnerIds;
import com.assessment.waitlist.model.OfferingConfig;
import com.assessment.waitlist.model.OfferingSnapshot;
import com.assessment.waitlist.model.OfferingSummary;
import com.assessment.waitlist.model.PromotionResult;
import com.assessment.waitlist.model.StoredResponse;
import com.assessment.waitlist.model.RegistrationState;
import com.assessment.waitlist.model.RegistrationStatus;
import com.assessment.waitlist.model.WaitlistPage;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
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
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * Single-offering enrollment service. All capacity, prerequisite, FIFO and promotion
 * logic lives here, guarded by one lock so check-then-act sequences are atomic.
 *
 * Policy: ineligible learners are rejected on enroll; at promotion time an ineligible
 * waitlisted learner is skipped but retains their position.
 */
public class InMemoryCourseOfferingService implements IdempotentOfferingService, StoreReadiness {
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
    private int capacity; // guarded by lock; starts at the configured capacity, changed only by changeCapacity

    /** Expired entries dropped per keyed request: bounded work under the lock. */
    private static final int PURGE_BATCH = 100;

    /** Cap on stored responses when none is configured. */
    public static final int DEFAULT_MAX_STORED_RESPONSES = 10_000;

    /**
     * Stored responses by scope digest (H2-07), oldest first; guarded by lock. At most {@code maxStored}: the oldest
     * is evicted first, and an evicted key behaves like one never used.
     */
    private final Map<String, Stored> stored = new LinkedHashMap<>();
    private final Clock clock;
    private final int maxStored;

    private record Stored(String requestHash, StoredResponse response, Instant storedAt) {
        boolean isLive(Instant now) {
            return storedAt.plus(RETENTION).isAfter(now);
        }
    }

    public InMemoryCourseOfferingService(OfferingConfig config, LearnerDirectory learnerDirectory) {
        this(config, learnerDirectory, Clock.systemUTC(), DEFAULT_MAX_STORED_RESPONSES);
    }

    /** {@code clock} only times the expiry of stored responses; {@code maxStored} (at least 1) caps their number. */
    public InMemoryCourseOfferingService(OfferingConfig config, LearnerDirectory learnerDirectory, Clock clock,
                                         int maxStored) {
        if (maxStored < 1) {
            throw new IllegalArgumentException("maxStored must be at least 1");
        }
        this.maxStored = maxStored;
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
        this.config = Objects.requireNonNull(config, "config must not be null");
        this.learnerDirectory = Objects.requireNonNull(learnerDirectory, "learnerDirectory must not be null");
        this.capacity = config.capacity();
    }

    @Override
    public EnrollResult enroll(String learnerId) {
        if (!LearnerIds.isValid(learnerId)) {
            return new EnrollResult(EnrollStatus.INVALID_REQUEST, learnerId, Optional.empty(), Set.of(),
                    LearnerIds.RULE);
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
            if (enrolled.size() < capacity) {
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
        if (!LearnerIds.isValid(learnerId)) {
            return new DropResult(DropStatus.INVALID_REQUEST, learnerId, Optional.empty(), List.of(),
                    LearnerIds.RULE);
        }
        List<String> lookupFailures = new ArrayList<>(); // exception class names, logged after the lock is released
        DropResult result;
        lock.lock();
        try {
            result = dropLocked(learnerId, lookupFailures);
        } finally {
            lock.unlock();
        }
        logPromotion(result, lookupFailures);
        return result;
    }

    /** Caller must hold the lock. */
    private DropResult dropLocked(String learnerId, List<String> lookupFailures) {
        if (enrolled.remove(learnerId)) {
            return promoteAfterDrop(learnerId, lookupFailures);
        }
        if (waitlist.remove(learnerId)) {
            queueKeys.remove(learnerId);
            return new DropResult(DropStatus.REMOVED_FROM_WAITLIST, learnerId, Optional.empty(), List.of(),
                    "Removed from waitlist; no seat opened.");
        }
        return new DropResult(DropStatus.NOT_ENROLLED, learnerId, Optional.empty(), List.of(),
                "Learner is neither enrolled nor waitlisted.");
    }

    @Override
    public IdempotentOutcome<EnrollResult> enroll(String learnerId, IdempotencyContext context,
                                                  Function<EnrollResult, StoredResponse> encoder) {
        Objects.requireNonNull(context, "context must not be null");
        Objects.requireNonNull(encoder, "encoder must not be null");
        if (!LearnerIds.isValid(learnerId)) {
            EnrollResult invalid = enroll(learnerId);
            return new IdempotentOutcome.Executed<>(invalid, encoder.apply(invalid));
        }
        lock.lock();
        try {
            return once(context, () -> enroll(learnerId), encoder); // the lock is reentrant
        } finally {
            lock.unlock();
        }
    }

    @Override
    public IdempotentOutcome<DropResult> drop(String learnerId, IdempotencyContext context,
                                              Function<DropResult, StoredResponse> encoder) {
        Objects.requireNonNull(context, "context must not be null");
        Objects.requireNonNull(encoder, "encoder must not be null");
        if (!LearnerIds.isValid(learnerId)) {
            DropResult invalid = drop(learnerId);
            return new IdempotentOutcome.Executed<>(invalid, encoder.apply(invalid));
        }
        List<String> lookupFailures = new ArrayList<>();
        IdempotentOutcome<DropResult> outcome;
        lock.lock();
        try {
            outcome = once(context, () -> dropLocked(learnerId, lookupFailures), encoder);
        } finally {
            lock.unlock();
        }
        if (outcome instanceof IdempotentOutcome.Executed<DropResult> executed) {
            logPromotion(executed.result(), lookupFailures);
        }
        return outcome;
    }

    /** Caller must hold the lock: replay a live stored response, or run the operation and store its response. */
    private <R> IdempotentOutcome<R> once(IdempotencyContext context, Supplier<R> operation,
                                          Function<R, StoredResponse> encoder) {
        Instant now = clock.instant();
        purgeExpired(now);
        Stored previous = stored.get(context.scopeHash());
        if (previous != null && previous.isLive(now)) {
            return previous.requestHash().equals(context.requestHash())
                    ? new IdempotentOutcome.Replayed<>(previous.response())
                    : new IdempotentOutcome.KeyReused<>();
        }
        R result = operation.get();
        StoredResponse response = encoder.apply(result);
        stored.remove(context.scopeHash()); // re-insert at the young end
        stored.put(context.scopeHash(), new Stored(context.requestHash(), response, now));
        if (stored.size() > maxStored) {
            Iterator<Stored> eldest = stored.values().iterator();
            eldest.next();
            eldest.remove();
        }
        return new IdempotentOutcome.Executed<>(result, response);
    }

    /** Caller must hold the lock. */
    private void purgeExpired(Instant now) {
        Iterator<Stored> oldest = stored.values().iterator();
        for (int i = 0; i < PURGE_BATCH && oldest.hasNext() && !oldest.next().isLive(now); i++) {
            oldest.remove();
        }
    }

    @Override
    public OfferingSnapshot getSnapshot() {
        lock.lock();
        try {
            return new OfferingSnapshot(config.offeringId(), capacity,
                    new ArrayList<>(enrolled), new ArrayList<>(waitlist),
                    capacity - enrolled.size());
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
            return new OfferingSummary(config.offeringId(), capacity, enrolled.size(), waitlist.size());
        } finally {
            lock.unlock();
        }
    }

    @Override
    public RegistrationStatus statusOf(String learnerId) {
        if (!LearnerIds.isValid(learnerId)) {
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

    @Override
    public PromotionResult fillOpenSeats() {
        List<String> lookupFailures = new ArrayList<>();
        PromotionResult result;
        lock.lock();
        try {
            result = fillLocked(lookupFailures);
        } finally {
            lock.unlock();
        }
        logFill(result.promotedLearnerIds().size(), result.skippedLearnerIds().size(), lookupFailures);
        return result;
    }

    @Override
    public CapacityResult changeCapacity(int newCapacity) {
        if (!CapacityResult.isValidCapacity(newCapacity)) {
            return new CapacityResult(CapacityStatus.INVALID_REQUEST, 0, List.of(), List.of(),
                    CapacityResult.RANGE_RULE);
        }
        List<String> lookupFailures = new ArrayList<>();
        CapacityResult result;
        lock.lock();
        try {
            result = changeCapacityLocked(newCapacity, lookupFailures);
        } finally {
            lock.unlock();
        }
        logFill(result.promotedLearnerIds().size(), result.skippedLearnerIds().size(), lookupFailures);
        return result;
    }

    /** Caller must hold the lock. */
    private CapacityResult changeCapacityLocked(int newCapacity, List<String> lookupFailures) {
        if (newCapacity == capacity) {
            return new CapacityResult(CapacityStatus.UNCHANGED, capacity, List.of(), List.of(),
                    "Capacity is already " + capacity + ".");
        }
        if (newCapacity < enrolled.size()) {
            return new CapacityResult(CapacityStatus.BELOW_ENROLLED, capacity, List.of(), List.of(),
                    "Capacity cannot be less than the " + enrolled.size() + " enrolled learners.");
        }
        capacity = newCapacity;
        PromotionResult filled = fillLocked(lookupFailures);
        return new CapacityResult(CapacityStatus.CHANGED, capacity, filled.promotedLearnerIds(),
                filled.skippedLearnerIds(), "Capacity set to " + capacity + "; promoted "
                + filled.promotedLearnerIds().size() + ".");
    }

    /**
     * Caller must hold the lock. Promotes eligible waitlisted learners in FIFO order until no seat is open or the
     * waitlist ends; ineligible learners are skipped and keep their place.
     */
    private PromotionResult fillLocked(List<String> lookupFailures) {
        List<String> promoted = new ArrayList<>();
        List<String> skipped = new ArrayList<>();
        Iterator<String> it = waitlist.iterator();
        while (enrolled.size() < capacity && it.hasNext()) {
            String candidateId = it.next();
            if (isEligibleCandidate(candidateId, lookupFailures)) {
                it.remove();
                queueKeys.remove(candidateId);
                enrolled.add(candidateId);
                promoted.add(candidateId);
            } else {
                skipped.add(candidateId);
            }
        }
        return new PromotionResult(promoted, skipped, capacity - enrolled.size());
    }

    /** Logs after the lock is released: counts and exception class names only, never a learner id. */
    private void logFill(int promoted, int skipped, List<String> lookupFailures) {
        for (String failure : lookupFailures) {
            LOG.log(System.Logger.Level.WARNING,
                    "Offering {0}: directory lookup failed for a waitlisted learner ({1}); skipping",
                    config.offeringId(), failure);
        }
        if (promoted > 0) {
            LOG.log(System.Logger.Level.DEBUG, "Offering {0}: {1} promoted to open seats, {2} skipped",
                    config.offeringId(), promoted, skipped);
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
}
