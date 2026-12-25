package com.assessment.waitlist.model;

/** Where a learner stands in the offering (S1-10). */
public enum RegistrationState {
    ENROLLED,
    WAITLISTED,
    /** Neither enrolled nor waitlisted: never registered and dropped are deliberately indistinguishable. */
    NOT_PRESENT,
    /** The id breaks the learner id rule; nothing was read. */
    INVALID_REQUEST
}
