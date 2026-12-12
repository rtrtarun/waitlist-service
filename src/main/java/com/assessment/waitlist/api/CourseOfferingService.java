package com.assessment.waitlist.api;

import com.assessment.waitlist.model.DropResult;
import com.assessment.waitlist.model.EnrollResult;
import com.assessment.waitlist.model.OfferingSnapshot;

public interface CourseOfferingService {
    /** Enrolls a learner, places them on the FIFO waitlist if full, or returns a clear rejection status. */
    EnrollResult enroll(String learnerId);

    /** Drops an enrolled or waitlisted learner; promotes earliest eligible waitlisted learner if a seat opens. */
    DropResult drop(String learnerId);

    /** Returns an immutable point-in-time view of offering state. */
    OfferingSnapshot getSnapshot();
}
