package com.assessment.waitlist.service;

import com.assessment.waitlist.api.LearnerDirectory;
import com.assessment.waitlist.model.Learner;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/** Thread-safe in-memory directory. Mutators exist for setup and test state transitions only. */
public class InMemoryLearnerDirectory implements LearnerDirectory {
    private final ConcurrentHashMap<String, Learner> learners = new ConcurrentHashMap<>();

    public Learner registerLearner(String learnerId, Set<String> completedCourses) {
        Learner learner = new Learner(learnerId, completedCourses);
        learners.put(learnerId, learner);
        return learner;
    }

    public Learner updateCompletedCourses(String learnerId, Set<String> completedCourses) {
        Learner updated = new Learner(learnerId, completedCourses);
        if (learners.replace(learnerId, updated) == null) {
            throw new IllegalArgumentException("Learner is not registered: " + learnerId);
        }
        return updated;
    }

    public boolean removeLearner(String learnerId) {
        return learnerId != null && learners.remove(learnerId) != null;
    }

    @Override
    public Optional<Learner> findLearner(String learnerId) {
        if (learnerId == null) {
            return Optional.empty();
        }
        return Optional.ofNullable(learners.get(learnerId));
    }
}
