package com.assessment.waitlist.model;

import java.util.List;

public record OfferingSnapshot(
        String offeringId,
        int capacity,
        List<String> enrolledIds,
        List<String> waitlistIds,
        int availableSeats
) {
    public OfferingSnapshot {
        enrolledIds = List.copyOf(enrolledIds);
        waitlistIds = List.copyOf(waitlistIds);
    }
}
