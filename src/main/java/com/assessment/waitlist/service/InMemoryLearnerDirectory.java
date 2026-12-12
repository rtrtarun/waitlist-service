package com.assessment.waitlist.service;

import com.assessment.waitlist.api.LearnerRegistry;
import com.assessment.waitlist.model.Learner;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/** Thread-safe in-memory directory. Mutators exist for setup and test state transitions only. */
public class InMemoryLearnerDirectory implements LearnerRegistry {
    private final ConcurrentHashMap<String, Learner> learners = new ConcurrentHashMap<>();

    @Override
    public Learner registerLearner(String learnerId, Set<String> completedCourses) {
        Learner learner = new Learner(learnerId, completedCourses);
        learners.put(learnerId, learner);
        return learner;
    }

    @Override
    public Learner updateCompletedCourses(String learnerId, Set<String> completedCourses) {
        Learner updated = new Learner(learnerId, completedCourses);
        if (learners.replace(learnerId, updated) == null) {
            throw new IllegalArgumentException("Learner is not registered: " + learnerId);
        }
        return updated;
    }

    @Override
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
