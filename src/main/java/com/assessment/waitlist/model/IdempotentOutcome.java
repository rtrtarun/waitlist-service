package com.assessment.waitlist.model;

/** What happened to a request that carried an Idempotency-Key (H2-07). */
public sealed interface IdempotentOutcome<R> {
    /** The operation ran now; {@code response} is what was stored with it. */
    record Executed<R>(R result, StoredResponse response) implements IdempotentOutcome<R> {
    }

    /** The same request ran before: nothing ran now and {@code response} is the stored one. */
    record Replayed<R>(StoredResponse response) implements IdempotentOutcome<R> {
    }

    /** The key was used before with a different request: nothing ran. */
    record KeyReused<R>() implements IdempotentOutcome<R> {
    }
}
