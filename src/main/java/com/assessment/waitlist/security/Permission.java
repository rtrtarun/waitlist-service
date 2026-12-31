package com.assessment.waitlist.security;

/** Permissions granted through roles (security-design 5.2). */
public enum Permission {
    /** Read the offering snapshot. */
    OFFERING_READ,
    /** Enroll or drop where the target learner id equals the token subject. */
    ENROLLMENT_SELF,
    /** Enroll or drop any learner. */
    ENROLLMENT_ANY,
    /** Create or replace learner records. */
    LEARNER_MANAGE,
    /** Change the offering definition, for example its capacity. Only ADMIN has it. */
    OFFERING_MANAGE
}
