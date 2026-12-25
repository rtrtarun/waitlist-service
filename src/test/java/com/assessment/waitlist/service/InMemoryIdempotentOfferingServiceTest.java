package com.assessment.waitlist.service;

import com.assessment.waitlist.api.IdempotentOfferingService;
import com.assessment.waitlist.api.LearnerRegistry;
import com.assessment.waitlist.model.OfferingConfig;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.Set;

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
                (InMemoryLearnerDirectory) directory, clock);
    }

    @Override
    protected void expireStoredResponses() {
        now = now.plus(IdempotentOfferingService.RETENTION).plus(Duration.ofSeconds(1));
    }
}
