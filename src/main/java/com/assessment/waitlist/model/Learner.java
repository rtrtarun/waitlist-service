package com.assessment.waitlist.model;

import java.util.Set;

public record Learner(String learnerId, Set<String> completedCourses) {
    public Learner {
        if (!LearnerIds.isValid(learnerId)) {
            throw new IllegalArgumentException(LearnerIds.RULE);
        }
        if (completedCourses == null) {
            throw new IllegalArgumentException("completedCourses must not be null.");
        }
        for (String course : completedCourses) {
            if (course == null || course.isBlank()) {
                throw new IllegalArgumentException("completedCourses must not contain null or blank IDs.");
            }
        }
        completedCourses = Set.copyOf(completedCourses);
    }
}
