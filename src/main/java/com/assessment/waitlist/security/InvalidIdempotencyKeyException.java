package com.assessment.waitlist.security;

/** The Idempotency-Key of a permitted request is not one value of the accepted shape (H2-07). Carries no key. */
public final class InvalidIdempotencyKeyException extends IllegalArgumentException {
    private static final long serialVersionUID = 1L;

    InvalidIdempotencyKeyException() {
        super("invalid Idempotency-Key");
    }
}
