package com.assessment.waitlist.security;

import java.util.Locale;
import java.util.Optional;

/** Roles a principal can hold (security-design 5.2). */
public enum Role {
    LEARNER,
    REGISTRAR,
    ADMIN;

    /**
     * Lenient parse of a claim string: surrounding whitespace and letter case are ignored.
     * Returns empty for null, blank or unknown values (callers ignore unknown roles).
     */
    public static Optional<Role> parse(String claim) {
        if (claim == null) {
            return Optional.empty();
        }
        String normalized = claim.trim().toUpperCase(Locale.ROOT);
        for (Role role : values()) {
            if (role.name().equals(normalized)) {
                return Optional.of(role);
            }
        }
        return Optional.empty();
    }
}
