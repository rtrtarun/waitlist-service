package com.assessment.waitlist.cli;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.io.StringReader;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;

class WaitlistShellTest {
    private record Run(int code, String out) {
    }

    private static Run run(String input, String... options) {
        ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        int code = WaitlistShell.run(options, new StringReader(input),
                new PrintStream(buffer, true, StandardCharsets.UTF_8), false);
        return new Run(code, buffer.toString(StandardCharsets.UTF_8));
    }

    @Test
    void aScriptedSessionEnrollsWaitlistsRefillsAndChangesCapacity() {
        Run r = run(String.join("\n",
                "# comment lines and blank lines are ignored",
                "",
                "learner alice CS101",
                "learner bob CS101",
                "learner carol",
                "enroll alice",
                "enroll carol",
                "enroll bob",
                "status bob",
                "capacity 2",
                "show",
                "capacity 1",
                "drop alice",
                "fill",
                "quit",
                "enroll never-read"), "--capacity", "1", "--prereq", "CS101");
        assertEquals(0, r.code());
        String out = r.out();
        assertTrue(out.contains("Offering CS201, capacity 1, prerequisites CS101."), out);
        assertTrue(out.contains("alice: ENROLLED."), out);
        assertTrue(out.contains("carol: PREREQUISITE_NOT_MET."), out);
        assertTrue(out.contains("bob: WAITLISTED. Offering is full; added to waitlist. Waitlist position 1."), out);
        assertTrue(out.contains("bob: WAITLISTED. Waitlist position 1."), out);
        assertTrue(out.contains("CHANGED. Capacity set to 2; promoted 1. Promoted: bob."), out);
        assertTrue(out.contains("  enrolled: alice, bob"), out);
        assertTrue(out.contains("BELOW_ENROLLED."), out);
        assertTrue(out.contains("alice: DROPPED. Dropped; no eligible waitlisted learner to promote."), out);
        assertTrue(out.contains("Promoted: (none). Open seats: 1."), out);
        assertFalse(out.contains("never-read"), "nothing runs after quit");
    }

    @Test
    void mistakesArePrintedAndTheSessionGoesOn() {
        Run r = run(String.join("\n", "bogus", "enroll", "capacity x", "capacity 0", "learner", "help", "show"));
        assertEquals(0, r.code());
        String out = r.out();
        assertTrue(out.contains("Unknown command: bogus."), out);
        assertTrue(out.contains("Usage: enroll <id>"), out);
        assertTrue(out.contains("Not a number: x"), out);
        assertTrue(out.contains("INVALID_REQUEST. " + com.assessment.waitlist.model.CapacityResult.RANGE_RULE), out);
        assertTrue(out.contains("Usage: learner <id> [COURSE,COURSE]"), out);
        assertTrue(out.contains("capacity <n>"), "help lists the commands");
        assertTrue(out.contains("CS201: capacity 2, 2 open"), out);
    }

    @Test
    void theEndOfTheInputEndsTheSession() {
        assertEquals(0, run("show").code());
    }

    @Test
    void badOptionsExitWithTwo() {
        assertEquals(2, run("", "--capacity").code());
        assertEquals(2, run("", "--capacity", "0").code());
        assertEquals(2, run("", "--colour", "red").code());
        assertTrue(run("", "--offering", "MATH9", "--capacity", "4").out().contains("Offering MATH9, capacity 4"));
    }
}
