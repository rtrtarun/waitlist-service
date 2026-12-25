package com.assessment.waitlist.model;

import java.util.Objects;

/** The response kept for an Idempotency-Key (H2-07): replayed exactly as first sent. */
public record StoredResponse(int status, String body) {
    public StoredResponse {
        Objects.requireNonNull(body, "body must not be null");
    }
}
