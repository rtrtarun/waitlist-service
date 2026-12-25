package com.assessment.waitlist.api;

import com.assessment.waitlist.model.DropResult;
import com.assessment.waitlist.model.EnrollResult;
import com.assessment.waitlist.model.IdempotencyContext;
import com.assessment.waitlist.model.IdempotentOutcome;
import com.assessment.waitlist.model.StoredResponse;
import java.time.Duration;
import java.util.function.Function;

/**
 * {@link CourseOfferingService#enroll} and {@link CourseOfferingService#drop} made safe to retry (H2-07). The domain
 * policy is the same; what is added is that the lookup of a stored response, the operation and the storing of its
 * response are one atomic step: the same lock (in-memory) or the same transaction under the offering row lock
 * (PostgreSQL). So of two requests with the same scope one runs and the other replays it.
 *
 * <p>Every domain result is stored, successful or not, except {@code INVALID_REQUEST}, which is decided before any
 * lock and needs no record. A failed operation (an exception) stores nothing.
 *
 * <p>{@code encoder} turns a result into the response to keep. It runs inside the lock or transaction, so it must be
 * pure: no I/O and no calls back into the service. It must not throw: PostgreSQL would roll the operation back with
 * the unstored response, but the in-memory store has already applied the operation by then and cannot undo it, so the
 * change would stay with nothing stored.
 *
 * <p>A store may hold a limited number of responses (the in-memory one does); an evicted key behaves like one never
 * used.
 */
public interface IdempotentOfferingService extends CourseOfferingService {
    /** How long a stored response is replayed; after this the key counts as unused. */
    Duration RETENTION = Duration.ofHours(24);

    IdempotentOutcome<EnrollResult> enroll(String learnerId, IdempotencyContext context,
                                           Function<EnrollResult, StoredResponse> encoder);

    IdempotentOutcome<DropResult> drop(String learnerId, IdempotencyContext context,
                                       Function<DropResult, StoredResponse> encoder);
}
