package com.assessment.waitlist.security;

import java.util.Set;

/**
 * The authenticated caller: the token subject and its roles. Immutable; the role set is copied.
 * The subject is kept exactly as issued (never trimmed or case-folded).
 */
public record Principal(String subject, Set<Role> roles) {
    public Principal {
        if (subject == null || subject.isBlank()) {
            throw new IllegalArgumentException("subject must not be blank");
        }
        if (roles == null) {
            throw new IllegalArgumentException("roles must not be null");
        }
        roles = Set.copyOf(roles); // rejects null elements, immutable
    }
}
