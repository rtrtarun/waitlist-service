package com.assessment.waitlist.http;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.Set;

import org.junit.jupiter.api.Test;

class PathDecodeTest {
    @Test
    void plusStaysLiteral() {
        assertEquals("a+b", WaitlistHttpServer.decode("a+b"));
    }

    @Test
    void encodedSlashIsDecoded() {
        assertEquals("a/b", WaitlistHttpServer.decode("a%2Fb"));
    }

    @Test
    void invalidUtf8BecomesReplacementCharacter() {
        assertEquals("\uFFFD", WaitlistHttpServer.decode("%FF"));
    }

    @Test
    void encodedLeadingSpaceIsKept() {
        assertEquals(" a", WaitlistHttpServer.decode("%20a"));
    }

    @Test
    void encodedPlusAndMultibyteDecode() {
        assertEquals("a+b", WaitlistHttpServer.decode("a%2Bb"));
        assertEquals("\u00e9", WaitlistHttpServer.decode("%C3%A9"));
    }

    @Test
    void completedCoursesAreDecodedSplitAndDeduplicated() {
        assertEquals(Set.of(), WaitlistHttpServer.completedCourses(null));
        assertEquals(Set.of(), WaitlistHttpServer.completedCourses("other=x&completedCourses"));
        assertEquals(Set.of("CS101", "MATH 1", "A+B"),
                WaitlistHttpServer.completedCourses("completedCourses=CS101,,MATH%201&completedCourses=A+B,CS101"));
    }

    @Test
    void undecodableQueryIsAnIllegalArgumentThatTheHandlerAnswersWithFixedText() {
        // the JDK server rejects bad escapes before the handler runs, so this is checked on the parser itself;
        // the decoder's message echoes the input, which is why the handler must not pass it on
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> WaitlistHttpServer.completedCourses("completedCourses=%zzsecret"));
        assertFalse(e.getMessage() == null);
    }
}
