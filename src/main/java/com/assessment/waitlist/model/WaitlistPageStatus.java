package com.assessment.waitlist.model;

/** Outcome of a waitlist page read (H2-01). */
public enum WaitlistPageStatus {
    /** The page was read; it may be empty. */
    OK,
    /** {@code after} was negative or {@code limit} was outside 1 to {@link WaitlistPage#MAX_LIMIT}; nothing was read. */
    INVALID_REQUEST
}
