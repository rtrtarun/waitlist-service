package com.assessment.waitlist.model;

/**
 * The learner id rule (design-spec section 2, rule 7; owner decision O6): non-null, non-empty, no leading or
 * trailing padding and no ISO control character anywhere. The token verifier applies the same padding predicate to
 * {@code sub}.
 */
public final class LearnerIds {
    /** Fixed text for rejections; it never echoes the rejected value. */
    public static final String RULE =
            "learnerId must be non-blank with no leading/trailing whitespace and no control characters.";

    private LearnerIds() {
    }

    public static boolean isValid(String id) {
        return id != null && !id.isEmpty()
                && !isPadding(id.charAt(0)) && !isPadding(id.charAt(id.length() - 1))
                && id.chars().noneMatch(Character::isISOControl);
    }

    /** Java whitespace (tab, newline, ASCII and most Unicode spaces) or any Unicode space separator (NBSP). */
    public static boolean isPadding(char c) {
        return Character.isWhitespace(c) || Character.isSpaceChar(c);
    }
}
