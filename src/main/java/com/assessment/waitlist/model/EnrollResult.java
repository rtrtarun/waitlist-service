package com.assessment.waitlist.model;

import java.util.Objects;
import java.util.Optional;
import java.util.Set;

public record EnrollResult(
        EnrollStatus status,
        String learnerId,
        Optional<Integer> waitlistPosition, // 1-based when WAITLISTED or ALREADY_WAITLISTED
        Set<String> missingPrerequisites,
        String reason
) {
    public EnrollResult {
        Objects.requireNonNull(status, "status must not be null");
        learnerId = (learnerId == null) ? "" : learnerId;
        waitlistPosition = (waitlistPosition == null) ? Optional.empty() : waitlistPosition;
        missingPrerequisites = (missingPrerequisites == null) ? Set.of() : Set.copyOf(missingPrerequisites);
        reason = (reason == null) ? "" : reason;
    }
}
