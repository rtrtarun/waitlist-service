package com.assessment.waitlist.model;

import java.util.Set;

public record OfferingConfig(String offeringId, int capacity, Set<String> prerequisites) {
    public OfferingConfig {
        if (offeringId == null || offeringId.isBlank() || !offeringId.equals(offeringId.strip())) {
            throw new IllegalArgumentException("offeringId must be non-blank with no leading/trailing whitespace.");
        }
        if (capacity < 1) {
            throw new IllegalArgumentException("capacity must be >= 1.");
        }
        if (prerequisites == null) {
            throw new IllegalArgumentException("prerequisites must not be null.");
        }
        for (String prereq : prerequisites) {
            if (prereq == null || prereq.isBlank()) {
                throw new IllegalArgumentException("prerequisites must not contain null or blank IDs.");
            }
        }
        prerequisites = Set.copyOf(prerequisites);
    }
}
