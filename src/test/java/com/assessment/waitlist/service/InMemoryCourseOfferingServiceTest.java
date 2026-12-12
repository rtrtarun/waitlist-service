package com.assessment.waitlist.service;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.assessment.waitlist.api.CourseOfferingService;
import com.assessment.waitlist.api.LearnerRegistry;
import com.assessment.waitlist.model.DropResult;
import com.assessment.waitlist.model.DropStatus;
import com.assessment.waitlist.model.OfferingConfig;
import com.assessment.waitlist.model.OfferingSnapshot;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;

class InMemoryCourseOfferingServiceTest extends CourseOfferingServiceTest {
    @Override
    protected LearnerRegistry createRegistry() {
        return new InMemoryLearnerDirectory();
    }

    @Override
    protected CourseOfferingService createService(int capacity) {
        return new InMemoryCourseOfferingService(new OfferingConfig("CS201", capacity, Set.of(PREREQ)), directory);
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
}
