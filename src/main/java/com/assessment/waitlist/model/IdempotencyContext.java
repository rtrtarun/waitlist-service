package com.assessment.waitlist.model;

import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Objects;

/**
 * What a store needs to recognise a retried request (H2-07). Both values are SHA-256 digests in hex, so a store holds
 * no raw key, subject or request.
 *
 * @param scopeHash   digest of (subject, operation, learnerId, key): where a stored response is found
 * @param requestHash digest of the rest of the request: a reuse of the key with another value is refused
 */
public record IdempotencyContext(String scopeHash, String requestHash) {
    public IdempotencyContext {
        Objects.requireNonNull(scopeHash, "scopeHash must not be null");
        Objects.requireNonNull(requestHash, "requestHash must not be null");
    }

    /** The scope is the authenticated subject first, so one caller can never reach another's stored response. */
    public static IdempotencyContext of(String subject, String operation, String learnerId, String key,
                                        String requestHash) {
        return new IdempotencyContext(digest(subject, operation, String.valueOf(learnerId), key), requestHash);
    }

    /**
     * SHA-256 over the parts, each prefixed with its length so that no two lists of parts give the same input. The
     * UTF-16 units are hashed directly: an unpaired surrogate is not folded into a replacement character.
     */
    public static String digest(String... parts) {
        try {
            MessageDigest sha = MessageDigest.getInstance("SHA-256");
            for (String part : parts) {
                update(sha, part.length() >>> 16);
                update(sha, part.length());
                for (int i = 0; i < part.length(); i++) {
                    update(sha, part.charAt(i));
                }
            }
            return HexFormat.of().formatHex(sha.digest());
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is required of every Java platform", e);
        }
    }

    private static void update(MessageDigest sha, int unit) {
        sha.update((byte) (unit >>> 8));
        sha.update((byte) unit);
    }
}
