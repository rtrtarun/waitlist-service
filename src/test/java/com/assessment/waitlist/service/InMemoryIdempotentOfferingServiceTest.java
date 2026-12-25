package com.assessment.waitlist.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.assessment.waitlist.api.IdempotentOfferingService;
import com.assessment.waitlist.api.LearnerRegistry;
import com.assessment.waitlist.model.EnrollResult;
import com.assessment.waitlist.model.IdempotentOutcome;
import com.assessment.waitlist.model.OfferingConfig;
import com.assessment.waitlist.model.OfferingSummary;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

class InMemoryIdempotentOfferingServiceTest extends IdempotentOfferingServiceTest {
    private Instant now = Instant.parse("2026-01-01T00:00:00Z");

    private final Clock clock = new Clock() {
        @Override
        public Instant instant() {
            return now;
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }
    };

    @Override
    protected LearnerRegistry createRegistry() {
        return new InMemoryLearnerDirectory();
    }

    @Override
    protected IdempotentOfferingService createService() {
        return new InMemoryCourseOfferingService(new OfferingConfig("CS201", 1, Set.of(PREREQ)),
                (InMemoryLearnerDirectory) directory, clock,
                InMemoryCourseOfferingService.DEFAULT_MAX_STORED_RESPONSES);
    }

    @Test
    void theOldestResponseIsEvictedAtTheCapAndItsKeyCountsAsUnused() {
        var capped = new InMemoryCourseOfferingService(new OfferingConfig("CS201", 1, Set.of(PREREQ)),
                (InMemoryLearnerDirectory) directory, clock, 2);
        for (String key : new String[] {"k1", "k2", "k3"}) {
            capped.enroll("a", context("a", "ENROLL", "a", key), IdempotentOfferingServiceTest::encode);
        }

        assertInstanceOf(IdempotentOutcome.Replayed.class,
                capped.enroll("a", context("a", "ENROLL", "a", "k3"), IdempotentOfferingServiceTest::encode));
        assertInstanceOf(IdempotentOutcome.Replayed.class,
                capped.enroll("a", context("a", "ENROLL", "a", "k2"), IdempotentOfferingServiceTest::encode));
        assertInstanceOf(IdempotentOutcome.Executed.class,
                capped.enroll("a", context("a", "ENROLL", "a", "k1"), IdempotentOfferingServiceTest::encode));
    }

    @Test
    void aCapBelowOneIsRejected() {
        assertThrows(IllegalArgumentException.class,
                () -> new InMemoryCourseOfferingService(new OfferingConfig("CS201", 1, Set.of()),
                        (InMemoryLearnerDirectory) directory, clock, 0));
    }

    /** The documented difference from PostgreSQL: the encoder must not throw, as memory has no rollback. */
    @Test
    void aThrowingEncoderLeavesTheChangeWithNothingStored() {
        assertThrows(IllegalStateException.class, () -> service.enroll("a", context("a", "ENROLL", "a", "k1"), r -> {
            throw new IllegalStateException("injected failure");
        }));

        assertEquals(List.of("a"), service.getSnapshot().enrolledIds());
        var retry = assertInstanceOf(IdempotentOutcome.Executed.class,
                service.enroll("a", context("a", "ENROLL", "a", "k1"), IdempotentOfferingServiceTest::encode));
        assertEquals("ALREADY_ENROLLED:a:Optional.empty", retry.response().body());
    }

    @Test
    void aCapOfOneKeepsOnlyTheNewestResponse() {
        var capped = new InMemoryCourseOfferingService(new OfferingConfig("CS201", 1, Set.of(PREREQ)),
                (InMemoryLearnerDirectory) directory, clock, 1);
        keyedEnroll(capped, "k1");

        assertInstanceOf(IdempotentOutcome.Replayed.class, keyedEnroll(capped, "k1"));
        keyedEnroll(capped, "k2");
        assertInstanceOf(IdempotentOutcome.Executed.class, keyedEnroll(capped, "k1"));
    }

    /**
     * Lookup rechecks expiry and the cap evicts the oldest first, so a purged entry only shows if the clock steps
     * back afterwards: a response that was merely expired would be replayed again.
     */
    @Test
    void aKeyedRequestPurgesOneBatchOfTheOldestExpiredResponses() {
        Instant start = now;
        for (int i = 1; i <= 101; i++) { // one more than the batch of 100
            keyedEnroll(service, "k" + i);
        }
        expireStoredResponses();
        keyedEnroll(service, "trigger");
        now = start;

        assertInstanceOf(IdempotentOutcome.Replayed.class, keyedEnroll(service, "k101"));
        assertInstanceOf(IdempotentOutcome.Executed.class, keyedEnroll(service, "k100"));
        assertInstanceOf(IdempotentOutcome.Executed.class, keyedEnroll(service, "k1"));
    }

    @Test
    void keyedRequestsReleaseTheLockForOtherThreads() throws Exception {
        keyedEnroll(service, "k1");
        assertEquals(1, summaryFromAnotherThread().enrolledCount());

        service.drop("a", context("a", "DROP", "a", "k1"), IdempotentOfferingServiceTest::encode);
        assertEquals(0, summaryFromAnotherThread().enrolledCount());
    }

    /** A leaked lock blocks the other (daemon) thread, so the wait times out instead of hanging the suite. */
    private OfferingSummary summaryFromAnotherThread() throws Exception {
        return CompletableFuture.supplyAsync(service::getSummary).get(5, TimeUnit.SECONDS);
    }

    private static IdempotentOutcome<EnrollResult> keyedEnroll(IdempotentOfferingService target, String key) {
        return target.enroll("a", context("a", "ENROLL", "a", key), IdempotentOfferingServiceTest::encode);
    }

    @Override
    protected void expireStoredResponses() {
        now = now.plus(IdempotentOfferingService.RETENTION).plus(Duration.ofSeconds(1));
    }
}
