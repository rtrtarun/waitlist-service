package com.assessment.waitlist.security;

import java.util.Objects;

/**
 * The caller is authenticated but not allowed to perform the operation (security-design 5.5 step 6, section 6).
 * Unchecked. Carries the missing permission for logs only; the message never contains the subject or the
 * target, so it is safe to log as is and is never sent to a client.
 */
public final class AccessDeniedException extends RuntimeException {
    private static final long serialVersionUID = 1L;

    private final Permission missingPermission;

    public AccessDeniedException(Permission missingPermission) {
        super("Missing permission: " + Objects.requireNonNull(missingPermission, "missingPermission must not be null"));
        this.missingPermission = missingPermission;
    }

    /** The permission that would have allowed the operation. */
    public Permission missingPermission() {
        return missingPermission;
    }
}
