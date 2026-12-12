package com.assessment.waitlist.service;

import com.assessment.waitlist.api.CourseOfferingService;
import com.assessment.waitlist.api.LearnerRegistry;
import com.assessment.waitlist.model.OfferingConfig;
import net.jqwik.api.PropertyDefaults;

/** The shared properties against the in-memory store: 1,000 tries each (test-strategy 6.2). */
@PropertyDefaults(tries = 1000)
class InMemoryCourseOfferingServiceProperties extends CourseOfferingServiceProperties {
    @Override
    protected LearnerRegistry newRegistry() {
        return new InMemoryLearnerDirectory();
    }

    @Override
    protected CourseOfferingService newService(OfferingConfig config, LearnerRegistry registry) {
        return new InMemoryCourseOfferingService(config, registry);
    }
}
