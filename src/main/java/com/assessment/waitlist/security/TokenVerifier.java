package com.assessment.waitlist.security;

/**
 * Turns a bearer token into an authenticated {@link Principal} (security-design 4).
 * Implementations are thread-safe and never log the token.
 */
public interface TokenVerifier {
    /**
     * Verifies the token and returns the caller it identifies.
     *
     * @throws AuthenticationException if the token is missing, malformed, unsigned, wrongly signed
     *     or fails a claim check; the message is a short reason for logs, never the token
     */
    Principal verify(String token) throws AuthenticationException;
}
