package com.assessment.waitlist.http;

import com.assessment.waitlist.model.CapacityStatus;
import com.assessment.waitlist.model.DropStatus;
import com.assessment.waitlist.model.EnrollStatus;

/** Maps domain statuses to HTTP status codes. Must stay in sync with openapi.yaml (checked by a contract test). */
final class HttpStatusMapper {
    private HttpStatusMapper() {}

    static int forEnroll(EnrollStatus status) {
        return switch (status) {
            case ENROLLED -> 201;
            case WAITLISTED -> 202;
            case ALREADY_ENROLLED, ALREADY_WAITLISTED -> 409;
            case PREREQUISITE_NOT_MET -> 422;
            case LEARNER_NOT_FOUND -> 404;
            case INVALID_REQUEST -> 400;
        };
    }

    static int forDrop(DropStatus status) {
        return switch (status) {
            case DROPPED, REMOVED_FROM_WAITLIST -> 200;
            case NOT_ENROLLED -> 404;
            case INVALID_REQUEST -> 400;
        };
    }

    static int forCapacity(CapacityStatus status) {
        return switch (status) {
            case CHANGED, UNCHANGED -> 200;
            case BELOW_ENROLLED -> 409;
            case INVALID_REQUEST -> 400;
        };
    }
}
