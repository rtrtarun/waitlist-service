package com.assessment.waitlist.http;

import com.assessment.waitlist.model.CapacityResult;
import com.assessment.waitlist.model.DropResult;
import com.assessment.waitlist.model.EnrollResult;
import com.assessment.waitlist.model.Learner;
import com.assessment.waitlist.model.OfferingSnapshot;
import com.assessment.waitlist.model.OfferingSummary;
import com.assessment.waitlist.model.PromotionResult;
import com.assessment.waitlist.model.RegistrationStatus;
import com.assessment.waitlist.model.WaitlistPage;
import java.util.Collection;
import java.util.TreeSet;

/** Minimal JSON writer for the fixed response shapes in the OpenAPI contract (no external dependency). */
final class Json {
    private Json() {}

    static String enrollResult(EnrollResult r) {
        return "{\"status\":" + quote(r.status().name())
                + ",\"learnerId\":" + quote(r.learnerId())
                + ",\"waitlistPosition\":" + r.waitlistPosition().map(String::valueOf).orElse("null")
                + ",\"missingPrerequisites\":" + array(new TreeSet<>(r.missingPrerequisites()))
                + ",\"reason\":" + quote(r.reason()) + "}";
    }

    static String dropResult(DropResult r) {
        return "{\"status\":" + quote(r.status().name())
                + ",\"learnerId\":" + quote(r.learnerId())
                + ",\"promotedLearnerId\":" + r.promotedLearnerId().map(Json::quote).orElse("null")
                + ",\"skippedLearnerIds\":" + array(r.skippedLearnerIds())
                + ",\"reason\":" + quote(r.reason()) + "}";
    }

    static String registrationStatus(RegistrationStatus s) {
        return "{\"learnerId\":" + quote(s.learnerId())
                + ",\"state\":" + quote(s.state().name())
                + ",\"waitlistPosition\":" + s.waitlistPosition().map(String::valueOf).orElse("null") + "}";
    }

    static String snapshot(OfferingSnapshot s) {
        return "{\"offeringId\":" + quote(s.offeringId())
                + ",\"capacity\":" + s.capacity()
                + ",\"availableSeats\":" + s.availableSeats()
                + ",\"enrolledIds\":" + array(s.enrolledIds())
                + ",\"waitlistIds\":" + array(s.waitlistIds()) + "}";
    }

    static String waitlistPage(WaitlistPage p) {
        return "{\"learnerIds\":" + array(p.learnerIds())
                + ",\"nextAfter\":" + (p.nextAfter().isPresent() ? String.valueOf(p.nextAfter().getAsLong()) : "null")
                + "}";
    }

    static String summary(OfferingSummary s) {
        return "{\"offeringId\":" + quote(s.offeringId())
                + ",\"capacity\":" + s.capacity()
                + ",\"enrolledCount\":" + s.enrolledCount()
                + ",\"waitlistedCount\":" + s.waitlistedCount()
                + ",\"availableSeats\":" + s.availableSeats() + "}";
    }

    static String promotionResult(PromotionResult r) {
        return "{\"promotedLearnerIds\":" + array(r.promotedLearnerIds())
                + ",\"skippedLearnerIds\":" + array(r.skippedLearnerIds())
                + ",\"availableSeats\":" + r.availableSeats() + "}";
    }

    static String capacityResult(CapacityResult r) {
        return "{\"status\":" + quote(r.status().name())
                + ",\"capacity\":" + r.capacity()
                + ",\"promotedLearnerIds\":" + array(r.promotedLearnerIds())
                + ",\"skippedLearnerIds\":" + array(r.skippedLearnerIds())
                + ",\"reason\":" + quote(r.reason()) + "}";
    }

    static String learner(Learner l) {
        return "{\"learnerId\":" + quote(l.learnerId())
                + ",\"completedCourses\":" + array(new TreeSet<>(l.completedCourses())) + "}";
    }

    /** RFC 9457 problem body for non-domain errors; the type slug is the lower-cased code with '-' for '_'. */
    static String problem(int status, String title, String code, String detail) {
        return "{\"type\":" + quote("urn:waitlist:problem:" + code.toLowerCase(java.util.Locale.ROOT).replace('_', '-'))
                + ",\"title\":" + quote(title)
                + ",\"status\":" + status
                + ",\"detail\":" + quote(detail)
                + ",\"code\":" + quote(code) + "}";
    }

    static String array(Collection<String> values) {
        StringBuilder sb = new StringBuilder("[");
        boolean first = true;
        for (String v : values) {
            if (!first) {
                sb.append(',');
            }
            sb.append(quote(v));
            first = false;
        }
        return sb.append(']').toString();
    }

    static String quote(String s) {
        StringBuilder sb = new StringBuilder("\"");
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"' -> sb.append("\\\"");
                case '\\' -> sb.append("\\\\");
                case '\n' -> sb.append("\\n");
                case '\r' -> sb.append("\\r");
                case '\t' -> sb.append("\\t");
                default -> {
                    if (c < 0x20) {
                        sb.append(String.format("\\u%04x", (int) c));
                    } else {
                        sb.append(c);
                    }
                }
            }
        }
        return sb.append('"').toString();
    }
}
