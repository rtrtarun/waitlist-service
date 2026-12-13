package com.assessment.waitlist.logging;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

class RequestContextTest {
    @Test
    void emptyOutsideARequestAndSettingASubjectThereDoesNothing() {
        assertNull(RequestContext.currentRequestId());
        RequestContext.setCurrentSubject("x");
        assertNull(RequestContext.currentSubject());
    }

    @Test
    void closingRestoresThePreviousContext() {
        try (RequestContext outer = RequestContext.open("outer")) {
            RequestContext.setCurrentSubject("s1");
            try (RequestContext inner = RequestContext.open("inner")) {
                assertEquals("inner", RequestContext.currentRequestId());
                assertNull(RequestContext.currentSubject());
            }
            assertEquals("outer", RequestContext.currentRequestId());
            assertEquals("s1", RequestContext.currentSubject());
        }
        assertNull(RequestContext.currentRequestId());
        assertNull(RequestContext.currentSubject());
    }

    @Test
    void aContextIsVisibleOnlyToItsOwnThread() throws Exception {
        AtomicReference<String> seenByOther = new AtomicReference<>("unset");
        try (RequestContext ignored = RequestContext.open("mine")) {
            Thread t = Thread.ofVirtual().start(() -> seenByOther.set(RequestContext.currentRequestId()));
            t.join();
            assertEquals("mine", RequestContext.currentRequestId());
        }
        assertNull(seenByOther.get());
    }

    @Test
    void aNullRequestIdIsRejected() {
        assertThrows(NullPointerException.class, () -> RequestContext.open(null));
    }
}
