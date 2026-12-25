package com.assessment.waitlist.model;

import java.util.Objects;
import java.util.Optional;

/**
 * One learner's own standing in the offering (security-design 13). Carries no other learner's id. The 1-based
 * {@code waitlistPosition} is present exactly when the state is {@code WAITLISTED}.
 */
public record RegistrationStatus(String learnerId, RegistrationState state, Optional<Integer> waitlistPosition) {
    public RegistrationStatus {
        Objects.requireNonNull(state, "state must not be null");
        waitlistPosition = (waitlistPosition == null) ? Optional.empty() : waitlistPosition;
        if (waitlistPosition.isPresent() != (state == RegistrationState.WAITLISTED)) {
            throw new IllegalArgumentException("a waitlist position goes with WAITLISTED only.");
        }
        if (waitlistPosition.isPresent() && waitlistPosition.get() < 1) {
            throw new IllegalArgumentException("waitlist position is 1-based.");
        }
    }
}
