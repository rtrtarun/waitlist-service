package com.assessment.waitlist.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.assessment.waitlist.api.IdempotentOfferingService;
import com.assessment.waitlist.api.LearnerRegistry;
import com.assessment.waitlist.model.IdempotentOutcome;
import com.assessment.waitlist.model.OfferingConfig;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Set;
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

    @Override
    protected void expireStoredResponses() {
        now = now.plus(IdempotentOfferingService.RETENTION).plus(Duration.ofSeconds(1));
    }
}
