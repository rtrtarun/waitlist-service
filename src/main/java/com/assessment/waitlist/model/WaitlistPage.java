package com.assessment.waitlist.model;

import java.util.List;
import java.util.Objects;
import java.util.OptionalLong;

/**
 * One page of the waitlist in FIFO order (H2-01), read with a keyset cursor.
 *
 * <p>Every waitlisted learner has a queue key: a positive number assigned when they join the waitlist, strictly
 * increasing along the queue, never changed while they wait and never reused. A page holds at most {@code limit} ids
 * whose key is greater than {@code after}, in queue order. {@code nextAfter} is the key of the last id on the page and
 * is present only when more learners waited behind it at the time of the read; it is the {@code after} of the next
 * page. Because keys do not move, a learner leaving ahead of the cursor (promotion or drop) shifts nothing: no id is
 * repeated and none is skipped. Keys are opaque to callers: only a returned {@code nextAfter} is meaningful.
 */
public record WaitlistPage(WaitlistPageStatus status, List<String> learnerIds, OptionalLong nextAfter) {
    /** The largest page a caller may ask for. */
    public static final int MAX_LIMIT = 100;

    public WaitlistPage {
        Objects.requireNonNull(status, "status must not be null");
        learnerIds = List.copyOf(learnerIds);
        nextAfter = (nextAfter == null) ? OptionalLong.empty() : nextAfter;
        if (nextAfter.isPresent() && (learnerIds.isEmpty() || nextAfter.getAsLong() < 1)) {
            throw new IllegalArgumentException("nextAfter needs a non-empty page and a positive queue key.");
        }
        if (status == WaitlistPageStatus.INVALID_REQUEST && (!learnerIds.isEmpty() || nextAfter.isPresent())) {
            throw new IllegalArgumentException("an invalid request carries no ids and no cursor.");
        }
    }

    /** A page that was read. */
    public static WaitlistPage of(List<String> learnerIds, OptionalLong nextAfter) {
        return new WaitlistPage(WaitlistPageStatus.OK, learnerIds, nextAfter);
    }

    /** The result for invalid paging arguments: no ids, no cursor, nothing read. */
    public static WaitlistPage invalidRequest() {
        return new WaitlistPage(WaitlistPageStatus.INVALID_REQUEST, List.of(), OptionalLong.empty());
    }

    /** True iff {@code after >= 0} and {@code 1 <= limit <= MAX_LIMIT}. */
    public static boolean isValidRequest(long after, int limit) {
        return after >= 0 && limit >= 1 && limit <= MAX_LIMIT;
    }
}
