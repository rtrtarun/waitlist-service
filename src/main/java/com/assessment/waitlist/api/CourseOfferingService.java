package com.assessment.waitlist.api;

import com.assessment.waitlist.model.DropResult;
import com.assessment.waitlist.model.EnrollResult;
import com.assessment.waitlist.model.OfferingSnapshot;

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
}
