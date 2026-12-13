package com.assessment.waitlist.logging;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class RequestIdsTest {
    private static boolean isGenerated(String id) {
        return UUID.fromString(id).toString().equals(id);
    }

    @Test
    void aSafeInboundIdIsKeptExactly() {
        for (String ok : List.of("a", "req-1", "A.b_c-9", "x".repeat(64), "0", "123e4567-e89b-12d3-a456-426614174000")) {
            assertEquals(ok, RequestIds.resolve(List.of(ok)));
        }
    }

    @Test
    void anAbsentEmptyOrUnsafeInboundIdIsReplacedByAUuid() {
        List<String> bad = List.of("", " ", "a b", "a\"b", "a/b", "a;b", "a,b", "x".repeat(65), "caf\u00E9", "a\u2028b",
                "a\nb", "a\rb", "a\u0000b", "{\"requestId\":1}", "<script>", "a%0Ab", "\uD800", "a ", " a");
        for (String b : bad) {
            String id = RequestIds.resolve(List.of(b));
            assertNotEquals(b, id);
            assertTrue(isGenerated(id), b);
        }
        assertTrue(isGenerated(RequestIds.resolve(null)));
        assertTrue(isGenerated(RequestIds.resolve(List.of())));
    }

    @Test
    void severalHeadersAreNeverTrusted() {
        List<String> two = new ArrayList<>(List.of("good-1", "good-2"));
        assertTrue(isGenerated(RequestIds.resolve(two)));
        List<String> withNull = new ArrayList<>();
        withNull.add(null);
        assertTrue(isGenerated(RequestIds.resolve(withNull)));
    }

    @Test
    void generatedIdsDoNotRepeat() {
        Set<String> seen = new HashSet<>();
        for (int i = 0; i < 200; i++) {
            assertTrue(seen.add(RequestIds.resolve(null)));
        }
    }
}
