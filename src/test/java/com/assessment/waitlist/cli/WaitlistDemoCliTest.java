package com.assessment.waitlist.cli;

import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;

class WaitlistDemoCliTest {
    @Test
    void mainRunsAndPrintsEnrollmentWaitlistAndPromotion() {
        PrintStream original = System.out;
        ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        System.setOut(new PrintStream(buffer, true, StandardCharsets.UTF_8));
        try {
            WaitlistDemoCli.main(new String[0]);
        } finally {
            System.setOut(original);
        }
        String out = buffer.toString(StandardCharsets.UTF_8);
        assertTrue(out.contains("enroll alice -> EnrollResult[status=ENROLLED"), out);
        assertTrue(out.contains("status=WAITLISTED"), out);
        assertTrue(out.contains("status=PREREQUISITE_NOT_MET"), out);
        assertTrue(out.contains("promotedLearnerId=Optional[carol]"), out);
        assertTrue(out.contains("OfferingSnapshot["), out);
    }
}
