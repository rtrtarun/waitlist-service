package com.assessment.waitlist.api;

import com.assessment.waitlist.model.CapacityResult;
import com.assessment.waitlist.model.DropResult;
import com.assessment.waitlist.model.EnrollResult;
import com.assessment.waitlist.model.OfferingSnapshot;
import com.assessment.waitlist.model.OfferingSummary;
import com.assessment.waitlist.model.PromotionResult;
import com.assessment.waitlist.model.RegistrationStatus;
import com.assessment.waitlist.model.WaitlistPage;

/**
 * Enrollment, drop and FIFO waitlist promotion for a single course offering.
 * Implementations must be thread-safe, never throw for domain failures, and leave state
 * unchanged for every non-success status.
 */
public interface CourseOfferingService {
    /**
     * Enrolls the learner if a seat is free and prerequisites are met; otherwise appends an eligible learner
     * to the tail of the waitlist. Ineligible learners are never enrolled or waitlisted.
     *
     * @return status {@code ENROLLED}, {@code WAITLISTED}, {@code ALREADY_ENROLLED}, {@code ALREADY_WAITLISTED},
     *         {@code PREREQUISITE_NOT_MET}, {@code LEARNER_NOT_FOUND} or {@code INVALID_REQUEST}
     */
    EnrollResult enroll(String learnerId);

    /**
     * Drops an enrolled learner and atomically promotes the earliest eligible waitlisted learner (ineligible
     * ones are skipped and keep their position), or removes a waitlisted learner without promotion.
     *
     * @return status {@code DROPPED}, {@code REMOVED_FROM_WAITLIST}, {@code NOT_ENROLLED} or {@code INVALID_REQUEST}
     */
    DropResult drop(String learnerId);

    /** Returns an immutable point-in-time view of the offering. */
    OfferingSnapshot getSnapshot();

    /**
     * Returns one page of the waitlist in FIFO order (H2-01): at most {@code limit} learner ids whose queue key is
     * greater than {@code after} (0 starts at the head), plus the cursor for the next page (see {@link WaitlistPage}).
     * Read-only, under the same lock (in-memory) or offering row lock (PostgreSQL) as {@link #getSnapshot()}.
     * Skipped-but-retained learners are listed in their place.
     *
     * @return status {@code OK}, or {@code INVALID_REQUEST} (no ids, nothing read) when {@code after < 0} or
     *         {@code limit} is outside 1 to {@link WaitlistPage#MAX_LIMIT}; checked before any lock or query
     */
    WaitlistPage getWaitlistPage(long after, int limit);

    /** Returns the counts of the offering, without any learner id (H2-01). Read-only, under the same lock as the snapshot. */
    OfferingSummary getSummary();

    /**
     * Returns one learner's own standing (security-design 13): enrolled, waitlisted with the 1-based position, or not
     * present. Read-only, under the same lock (in-memory) or offering row lock (PostgreSQL) as {@link #getSnapshot()}.
     * The learner directory is not consulted.
     *
     * @return state {@code ENROLLED}, {@code WAITLISTED}, {@code NOT_PRESENT}, or {@code INVALID_REQUEST} (nothing
     *         read; checked before any lock or query) for an id that breaks the learner id rule (null included)
     */
    RegistrationStatus statusOf(String learnerId);

    /**
     * Fills the open seats from the waitlist. The store examines the waitlist in FIFO order and promotes each eligible
     * learner until no seat is open or the waitlist ends. An ineligible learner is skipped and keeps their place.
     * Use it after a waitlisted learner completes a prerequisite while a seat is open. It is safe to call at any
     * time: with no open seat or no eligible learner it changes nothing. Atomic, under the same lock (in-memory) or
     * offering row lock (PostgreSQL) as {@link #drop(String)}.
     */
    PromotionResult fillOpenSeats();

    /**
     * Sets a new capacity. An increase fills the new seats from the waitlist with the rule of
     * {@link #fillOpenSeats()}. A decrease is refused when it is less than the number of enrolled learners, so a
     * change never removes an enrolled learner. Atomic, under the same lock as {@link #drop(String)}.
     *
     * @return status {@code CHANGED}, {@code UNCHANGED}, {@code BELOW_ENROLLED}, or {@code INVALID_REQUEST} (nothing
     *         read; checked before any lock or query) for a capacity outside 1 to {@link CapacityResult#MAX_CAPACITY}
     */
    CapacityResult changeCapacity(int newCapacity);
}
