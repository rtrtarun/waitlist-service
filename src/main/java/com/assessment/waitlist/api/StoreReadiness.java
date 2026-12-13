package com.assessment.waitlist.api;

/**
 * Readiness of the store behind an offering service (H2-02): whether it can serve a request right now. Kept apart from
 * {@link CourseOfferingService} so the domain contract does not change.
 */
public interface StoreReadiness {
    /**
     * Runs a trivial query against the store and returns whether it answered in time. Never throws and never exposes
     * the cause of a failure: a store that does not answer within 2 seconds is not ready.
     */
    boolean isReady();
}
