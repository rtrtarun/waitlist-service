package com.assessment.waitlist.model;

import java.util.List;
import java.util.Objects;

/**
 * The result of a capacity change.
 *
 * <p>A change never removes an enrolled learner: a capacity less than the enrolled count is refused. An increase
 * fills the new seats from the waitlist with the same rule as {@link PromotionResult}.
 *
 * @param status the outcome
 * @param capacity the capacity after the operation (the old capacity when nothing changed; 0 for
 *                 {@code INVALID_REQUEST}, because the store reads nothing)
 * @param promotedLearnerIds the learners who got a new seat, in the order of promotion
 * @param skippedLearnerIds the ineligible learners that the store examined, in queue order
 * @param reason a short text for people
 */
public record CapacityResult(
        CapacityStatus status,
        int capacity,
        List<String> promotedLearnerIds,
        List<String> skippedLearnerIds,
        String reason
) {
    /** The largest capacity that a caller can set. */
    public static final int MAX_CAPACITY = 100_000;

    /** The text for a capacity out of range. */
    public static final String RANGE_RULE = "capacity must be an integer from 1 to " + MAX_CAPACITY + ".";

    public CapacityResult {
        Objects.requireNonNull(status, "status must not be null");
        promotedLearnerIds = (promotedLearnerIds == null) ? List.of() : List.copyOf(promotedLearnerIds);
        skippedLearnerIds = (skippedLearnerIds == null) ? List.of() : List.copyOf(skippedLearnerIds);
        reason = (reason == null) ? "" : reason;
    }

    /** True when {@code capacity} is a capacity that a caller can set. */
    public static boolean isValidCapacity(int capacity) {
        return capacity >= 1 && capacity <= MAX_CAPACITY;
    }
}
