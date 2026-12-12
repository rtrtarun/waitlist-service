package com.assessment.waitlist.http;

import static org.junit.jupiter.api.Assertions.assertEquals;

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
}
