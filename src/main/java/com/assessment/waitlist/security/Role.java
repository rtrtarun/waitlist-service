package com.assessment.waitlist.security;

import java.util.Locale;
import java.util.Optional;
import java.util.regex.Pattern;

/** Roles a principal can hold (security-design 5.2). */
public enum Role {
    LEARNER,
    REGISTRAR,
    ADMIN;

    private static final Pattern ASCII_LETTERS = Pattern.compile("[A-Za-z]+");

    /**
     * Lenient parse of a claim string: surrounding whitespace ({@link String#strip()}) and ASCII
     * letter case are ignored. Only ASCII letters are accepted, so look-alikes such as the dotless i
     * (U+0131) or the long s (U+017F), which upper-case to ASCII letters, and control
     * characters never match a role. Returns empty for null, blank or unknown values (callers ignore
     * unknown roles).
     */
    public static Optional<Role> parse(String claim) {
        if (claim == null) {
            return Optional.empty();
        }
        String stripped = claim.strip();
        if (!ASCII_LETTERS.matcher(stripped).matches()) {
            return Optional.empty();
        }
        String normalized = stripped.toUpperCase(Locale.ROOT);
        for (Role role : values()) {
            if (role.name().equals(normalized)) {
                return Optional.of(role);
            }
        }
        return Optional.empty();
    }
}
