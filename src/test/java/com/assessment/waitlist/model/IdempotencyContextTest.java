package com.assessment.waitlist.model;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import org.junit.jupiter.api.Test;

/** H2-07: the digest input, built here independently of the code under test. */
class IdempotencyContextTest {

    /** Each part as its 32-bit length, then its UTF-16 units, all big-endian. */
    private static String expected(String... parts) throws IOException, NoSuchAlgorithmException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (DataOutputStream out = new DataOutputStream(bytes)) {
            for (String part : parts) {
                out.writeInt(part.length());
                out.writeChars(part);
            }
        }
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes.toByteArray()));
    }

    @Test
    void digestKeepsTheHighByteOfEveryUnit() throws Exception {
        String[] parts = {"\u0141\u20AC\uD800", "x".repeat(300), ""};

        assertEquals(expected(parts), IdempotencyContext.digest(parts));
    }

    @Test
    void digestKeepsTheHighHalfOfALongPartsLength() throws Exception {
        String part = "x".repeat(65_536);

        assertEquals(expected(part), IdempotencyContext.digest(part));
    }
}
