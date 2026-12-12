package com.assessment.waitlist.model;

import java.util.List;
import java.util.Objects;
import java.util.Optional;

public record DropResult(
        DropStatus status,
        String learnerId,
        Optional<String> promotedLearnerId,
        List<String> skippedLearnerIds,
        String reason
) {
    public DropResult {
        Objects.requireNonNull(status, "status must not be null");
        learnerId = (learnerId == null) ? "" : learnerId;
        promotedLearnerId = (promotedLearnerId == null) ? Optional.empty() : promotedLearnerId;
        skippedLearnerIds = (skippedLearnerIds == null) ? List.of() : List.copyOf(skippedLearnerIds);
        reason = (reason == null) ? "" : reason;
    }
}
