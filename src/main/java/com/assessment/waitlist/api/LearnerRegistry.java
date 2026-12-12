package com.assessment.waitlist.api;

import com.assessment.waitlist.model.Learner;
import java.util.Set;

/** Read contract plus the setup/test mutators for the learner store. Implementations must be thread-safe. */
public interface LearnerRegistry extends LearnerDirectory {
    /** Creates or replaces a learner. Throws IllegalArgumentException for invalid ids or course sets. */
    Learner registerLearner(String learnerId, Set<String> completedCourses);

    /** Replaces the completed courses of an existing learner; IllegalArgumentException if not registered. */
    Learner updateCompletedCourses(String learnerId, Set<String> completedCourses);

    /** Removes a learner; returns whether one existed. */
    boolean removeLearner(String learnerId);
}
