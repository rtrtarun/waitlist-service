package com.assessment.waitlist.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.assessment.waitlist.api.CourseOfferingService;
import com.assessment.waitlist.api.LearnerRegistry;
import com.assessment.waitlist.model.DropResult;
import com.assessment.waitlist.model.DropStatus;
import com.assessment.waitlist.model.EnrollResult;
import com.assessment.waitlist.model.EnrollStatus;
import com.assessment.waitlist.model.OfferingConfig;
import com.assessment.waitlist.model.OfferingSnapshot;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import java.util.logging.SimpleFormatter;
import org.junit.jupiter.api.Test;

class InMemoryCourseOfferingServiceTest extends CourseOfferingServiceTest {
    @Override
    protected LearnerRegistry createRegistry() {
        return new InMemoryLearnerDirectory();
    }

    @Override
    protected CourseOfferingService createService(int capacity) {
        return createService(capacity, Set.of(PREREQ));
    }

    @Override
    protected CourseOfferingService createService(int capacity, Set<String> prerequisites) {
        return new InMemoryCourseOfferingService(new OfferingConfig("CS201", capacity, prerequisites), directory);
    }

    @Test
    void getSummaryReleasesTheLockForOtherThreads() throws Exception {
        eligible("s1");
        CourseOfferingService svc = createService(1);
        svc.getSummary();
        // Another thread: the lock is reentrant, so this thread could not tell that it is still held.
        FutureTask<EnrollResult> enroll = new FutureTask<>(() -> svc.enroll("s1"));
        Thread other = new Thread(enroll);
        other.setDaemon(true); // a leaked lock is not interruptible and must not keep the JVM alive
        other.start();
        assertEquals(EnrollStatus.ENROLLED, enroll.get(5, TimeUnit.SECONDS).status());
    }

    @Test
    void directoryFailureForOneCandidateDuringPromotionDoesNotLoseSeatOrOrder() {
        eligible("s1", "s2", "bad", "ok");
        AtomicBoolean directoryDown = new AtomicBoolean(false);
        CourseOfferingService svc = new InMemoryCourseOfferingService(
                new OfferingConfig("CS201", 2, Set.of(PREREQ)), id -> {
                    if (directoryDown.get() && id.equals("bad")) {
                        throw new IllegalStateException("directory down");
                    }
                    return directory.findLearner(id);
                });
        for (String id : List.of("s1", "s2", "bad", "ok")) {
            svc.enroll(id);
        }
        directoryDown.set(true);

        DropResult r = svc.drop("s1");
        assertEquals(DropStatus.DROPPED, r.status());
        assertEquals(Optional.of("ok"), r.promotedLearnerId());
        assertEquals(List.of("bad"), r.skippedLearnerIds());
        OfferingSnapshot s = svc.getSnapshot();
        assertEquals(List.of("s2", "ok"), s.enrolledIds());
        assertEquals(List.of("bad"), s.waitlistIds());
        assertInvariants(s);
    }

    @Test
    void promotionLogsCarryNoLearnerIdsAndNoStackTraces() {
        // ids may hold a line separator (not a control character); the domain log must carry neither them nor a throwable
        String dropped = "drop\u2028SPLIT-1";
        String bad = "bad\u2028SPLIT-2";
        String good = "good\u2028SPLIT-3";
        eligible(dropped, bad, good);
        AtomicBoolean directoryDown = new AtomicBoolean(false);
        CourseOfferingService svc = new InMemoryCourseOfferingService(
                new OfferingConfig("CS201", 1, Set.of(PREREQ)), id -> {
                    if (directoryDown.get() && id.equals(bad)) {
                        throw new IllegalStateException("directory down " + id);
                    }
                    return directory.findLearner(id);
                });
        svc.enroll(dropped);
        svc.enroll(bad);
        svc.enroll(good);
        directoryDown.set(true);

        Logger logger = Logger.getLogger(InMemoryCourseOfferingService.class.getName());
        List<LogRecord> records = new CopyOnWriteArrayList<>();
        Handler capture = new Handler() {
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
        Level previousLevel = logger.getLevel();
        boolean previousUseParent = logger.getUseParentHandlers();
        logger.setLevel(Level.ALL);
        logger.setUseParentHandlers(false);
        logger.addHandler(capture);
        try {
            DropResult r = svc.drop(dropped);
            assertEquals(Optional.of(good), r.promotedLearnerId());
        } finally {
            logger.removeHandler(capture);
            logger.setLevel(previousLevel);
            logger.setUseParentHandlers(previousUseParent);
        }

        assertTrue(records.stream().anyMatch(rec -> rec.getLevel() == Level.WARNING), "the lookup failure is logged");
        for (LogRecord rec : records) {
            String line = new SimpleFormatter().formatMessage(rec);
            assertFalse(line.contains("SPLIT") || line.contains("\n"), line);
            assertNull(rec.getThrown(), "no stack trace in domain logs");
        }
        assertTrue(records.stream().anyMatch(rec -> new SimpleFormatter().formatMessage(rec)
                .contains(IllegalStateException.class.getName())), "class name only");
    }
}
