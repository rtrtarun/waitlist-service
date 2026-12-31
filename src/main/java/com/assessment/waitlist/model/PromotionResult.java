package com.assessment.waitlist.model;

import java.util.List;

/**
 * The result of a request to fill the open seats from the waitlist.
 *
 * <p>The store examines the waitlist in FIFO order. It promotes each eligible learner until no seat is open or the
 * waitlist ends. An ineligible learner is skipped and keeps their place (skip-and-retain).
 *
 * @param promotedLearnerIds the learners who got a seat, in the order of promotion
 * @param skippedLearnerIds the ineligible learners that the store examined, in queue order
 * @param availableSeats the open seats after the operation
 */
public record PromotionResult(List<String> promotedLearnerIds, List<String> skippedLearnerIds, int availableSeats) {
    public PromotionResult {
        promotedLearnerIds = (promotedLearnerIds == null) ? List.of() : List.copyOf(promotedLearnerIds);
        skippedLearnerIds = (skippedLearnerIds == null) ? List.of() : List.copyOf(skippedLearnerIds);
        if (availableSeats < 0) {
            throw new IllegalArgumentException("availableSeats must be >= 0.");
        }
    }
}
