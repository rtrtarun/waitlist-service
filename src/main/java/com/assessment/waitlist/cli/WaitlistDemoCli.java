package com.assessment.waitlist.cli;

import com.assessment.waitlist.model.OfferingConfig;
import com.assessment.waitlist.service.InMemoryCourseOfferingService;
import com.assessment.waitlist.service.InMemoryLearnerDirectory;
import java.util.Set;

/** Thin demo runner; contains no business logic. */
public final class WaitlistDemoCli {
    private WaitlistDemoCli() {}

    public static void main(String[] args) {
        InMemoryLearnerDirectory dir = new InMemoryLearnerDirectory();
        for (String id : new String[] {"alice", "bob", "carol", "dave"}) {
            dir.registerLearner(id, Set.of("CS101"));
        }
        dir.registerLearner("erin", Set.of());
        InMemoryCourseOfferingService svc =
                new InMemoryCourseOfferingService(new OfferingConfig("CS201", 2, Set.of("CS101")), dir);

        for (String id : new String[] {"alice", "bob", "carol", "dave", "erin", "alice"}) {
            System.out.println("enroll " + id + " -> " + svc.enroll(id));
        }
        System.out.println("drop alice -> " + svc.drop("alice"));
        System.out.println("drop alice -> " + svc.drop("alice"));
        System.out.println(svc.getSnapshot());
    }
}
