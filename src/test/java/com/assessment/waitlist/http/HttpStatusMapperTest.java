package com.assessment.waitlist.http;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.assessment.waitlist.model.DropStatus;
import com.assessment.waitlist.model.EnrollStatus;
import java.util.EnumMap;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

/** Expected codes come from docs/architecture.md (status table); every enum value must be listed here. */
class HttpStatusMapperTest {
    private static final Map<EnrollStatus, Integer> ENROLL = new EnumMap<>(EnrollStatus.class);
    private static final Map<DropStatus, Integer> DROP = new EnumMap<>(DropStatus.class);

    static {
        ENROLL.put(EnrollStatus.ENROLLED, 201);
        ENROLL.put(EnrollStatus.WAITLISTED, 202);
        ENROLL.put(EnrollStatus.ALREADY_ENROLLED, 409);
        ENROLL.put(EnrollStatus.ALREADY_WAITLISTED, 409);
        ENROLL.put(EnrollStatus.PREREQUISITE_NOT_MET, 422);
        ENROLL.put(EnrollStatus.LEARNER_NOT_FOUND, 404);
        ENROLL.put(EnrollStatus.INVALID_REQUEST, 400);
        DROP.put(DropStatus.DROPPED, 200);
        DROP.put(DropStatus.REMOVED_FROM_WAITLIST, 200);
        DROP.put(DropStatus.NOT_ENROLLED, 404);
        DROP.put(DropStatus.INVALID_REQUEST, 400);
    }

    @ParameterizedTest
    @EnumSource(EnrollStatus.class)
    void everyEnrollStatusMapsToItsDocumentedCode(EnrollStatus status) {
        assertTrue(ENROLL.containsKey(status), "test table has no expected code for " + status);
        assertEquals(ENROLL.get(status), HttpStatusMapper.forEnroll(status));
    }

    @ParameterizedTest
    @EnumSource(DropStatus.class)
    void everyDropStatusMapsToItsDocumentedCode(DropStatus status) {
        assertTrue(DROP.containsKey(status), "test table has no expected code for " + status);
        assertEquals(DROP.get(status), HttpStatusMapper.forDrop(status));
    }

    @Test
    void expectedTablesCoverExactlyTheEnumValues() {
        assertEquals(EnrollStatus.values().length, ENROLL.size());
        assertEquals(DropStatus.values().length, DROP.size());
    }
}
