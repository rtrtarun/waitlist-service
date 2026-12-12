package com.assessment.waitlist.security;

/**
 * A token was rejected (security-design 4, 6). The message is a fixed, short reason for logs only
 * (for example "expired"); it never contains the token, a secret or claim values, and is never
 * sent to the caller. No cause is attached, so library messages that may echo claim values
 * cannot reach a log through a stack trace.
 */
public class AuthenticationException extends Exception {
    private static final long serialVersionUID = 1L;

    public AuthenticationException(String reason) {
        super(reason);
    }
}
