package com.assessment.waitlist.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.assessment.waitlist.model.DropStatus;
import com.assessment.waitlist.model.IdempotencyContext;
import com.assessment.waitlist.model.Learner;
import com.assessment.waitlist.model.OfferingConfig;
import com.assessment.waitlist.model.StoredResponse;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import java.util.logging.SimpleFormatter;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** T-08c: the DEBUG promotion line and in-memory readiness. */
class InMemoryPromotionLogTest {
    private final Logger logger = Logger.getLogger(InMemoryCourseOfferingService.class.getName());
    private final List<LogRecord> records = new CopyOnWriteArrayList<>();
    private final Handler capture = new Handler() {
        @Override
        public void publish(LogRecord record) {
            records.add(record);
        }

        @Override
        public void flush() {
        }

        @Override
        public void close() {
        }
    };
    private Level previousLevel;
    private boolean previousUseParent;

    // no prerequisites: every known learner is eligible
    private final InMemoryCourseOfferingService service = new InMemoryCourseOfferingService(
            new OfferingConfig("CS201", 1, Set.of()), id -> Optional.of(new Learner(id, Set.of())));

    @BeforeEach
    void captureLog() {
        previousLevel = logger.getLevel();
        previousUseParent = logger.getUseParentHandlers();
        logger.setLevel(Level.ALL);
        logger.setUseParentHandlers(false);
        logger.addHandler(capture);
    }

    @AfterEach
    void restoreLog() {
        logger.removeHandler(capture);
        logger.setLevel(previousLevel);
        logger.setUseParentHandlers(previousUseParent);
    }

    @Test
    void promotionEmitsOneDebugLineWithoutLearnerIds() {
        service.enroll("learner-dropped");
        service.enroll("learner-promoted");

        assertEquals(Optional.of("learner-promoted"), service.drop("learner-dropped").promotedLearnerId());

        assertEquals(1, records.size());
        LogRecord record = records.get(0);
        assertEquals(Level.FINE, record.getLevel()); // System.Logger DEBUG
        String line = new SimpleFormatter().formatMessage(record);
        assertTrue(line.contains("CS201") && line.contains("promoted"), line);
        assertFalse(line.contains("learner-"), line);
    }

    @Test
    void aKeyedDropLogsItsPromotionOnceAndAReplayLogsNothing() {
        service.enroll("learner-dropped");
        service.enroll("learner-promoted");
        IdempotencyContext context = IdempotencyContext.of("s", "DROP", "learner-dropped", "k1", "request");

        for (int i = 0; i < 2; i++) {
            service.drop("learner-dropped", context, r -> new StoredResponse(200, r.status().name()));
        }

        assertEquals(1, records.size());
        assertEquals(Level.FINE, records.get(0).getLevel());
        assertTrue(new SimpleFormatter().formatMessage(records.get(0)).contains("promoted"));
    }

    @Test
    void dropsThatPromoteNobodyEmitNothing() {
        service.enroll("s1");
        service.enroll("s2");

        assertEquals(DropStatus.REMOVED_FROM_WAITLIST, service.drop("s2").status());
        assertEquals(DropStatus.DROPPED, service.drop("s1").status()); // empty waitlist
        assertEquals(DropStatus.NOT_ENROLLED, service.drop("s1").status());
        assertEquals(DropStatus.INVALID_REQUEST, service.drop(" ").status());

        assertTrue(records.isEmpty(), () -> "unexpected log records: " + records.size());
    }

    @Test
    void inMemoryStoreIsAlwaysReady() {
        assertTrue(service.isReady());
    }
}
