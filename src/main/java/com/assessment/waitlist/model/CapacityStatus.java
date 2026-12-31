package com.assessment.waitlist.model;

/** The outcome of a capacity change. */
public enum CapacityStatus {
    /** The capacity changed. When it increased, eligible waitlisted learners got the new seats. */
    CHANGED,
    /** The new capacity is the same as the current capacity. Nothing changed. */
    UNCHANGED,
    /** The new capacity is less than the number of enrolled learners. Nothing changed. */
    BELOW_ENROLLED,
    /** The new capacity is out of range. Nothing changed. */
    INVALID_REQUEST
}
