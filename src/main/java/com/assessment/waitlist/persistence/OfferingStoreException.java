package com.assessment.waitlist.persistence;

/** Unexpected persistence failure. The surrounding transaction has been rolled back, so no partial state exists. */
public class OfferingStoreException extends RuntimeException {
    private static final long serialVersionUID = 1L;

    public OfferingStoreException(String message, Throwable cause) {
        super(message, cause);
    }
}
