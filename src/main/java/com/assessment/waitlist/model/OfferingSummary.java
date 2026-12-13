package com.assessment.waitlist.model;

import java.util.Objects;

/**
 * Counts-only view of the offering (H2-01): what the snapshot shows, without any learner id. {@link #availableSeats()}
 * is derived, so it always equals {@code capacity - enrolledCount}.
 */
public record OfferingSummary(String offeringId, int capacity, int enrolledCount, int waitlistedCount) {
    public OfferingSummary {
        Objects.requireNonNull(offeringId, "offeringId must not be null");
        if (capacity < 1 || enrolledCount < 0 || waitlistedCount < 0) {
            throw new IllegalArgumentException("capacity must be >= 1 and counts must be >= 0.");
        }
    }

    public int availableSeats() {
        return capacity - enrolledCount;
    }
}
