package com.assessment.waitlist.model;

import java.util.Set;

public record Learner(String learnerId, Set<String> completedCourses) {
    public Learner {
        if (learnerId == null || learnerId.isBlank() || !learnerId.equals(learnerId.strip())) {
            throw new IllegalArgumentException("learnerId must be non-blank with no leading/trailing whitespace.");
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
