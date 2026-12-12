package com.assessment.waitlist.api;

import com.assessment.waitlist.model.Learner;
import java.util.Optional;

public interface LearnerDirectory {
    /** Returns the learner's current record for live prerequisite evaluation. */
    Optional<Learner> findLearner(String learnerId);
}
