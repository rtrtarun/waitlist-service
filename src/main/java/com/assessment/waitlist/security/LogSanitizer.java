package com.assessment.waitlist.security;

import java.util.Locale;

/**
 * The one shared helper that makes a caller-controlled value safe to write into a log line (security-design 8).
 *
 * <p>Escapes, so that no value can split a log line, forge another field or hide characters:
 * {@code \r}, {@code \n}, {@code \t} as two-character escapes; every other ISO control character, Unicode line and
 * paragraph separators, format characters (for example bidi overrides and zero-width characters) and unpaired
 * surrogates as {@code \}{@code uXXXX} per UTF-16 unit (a supplementary code point becomes two such escapes, so every
 * escape has exactly four hex digits); the backslash and the double quote as {@code \\} and {@code \"}, so the escaped
 * form is unambiguous and a value can be written between double quotes. The result is cut to at most
 * {@value #MAX_LENGTH} characters (never inside an escape sequence or a surrogate pair) followed by
 * {@value #TRUNCATION_MARKER}.
 */
public final class LogSanitizer {
    /** Most characters of escaped output kept before the truncation marker. */
    public static final int MAX_LENGTH = 128;
    /** Appended after a truncated value. */
    public static final String TRUNCATION_MARKER = "...[truncated]";

    private LogSanitizer() {
    }

    /** The escaped, length-bounded form of {@code value}; the four characters {@code null} for a null value. */
    public static String sanitize(String value) {
        if (value == null) {
            return "null";
        }
        StringBuilder out = new StringBuilder(Math.min(value.length(), MAX_LENGTH) + TRUNCATION_MARKER.length());
        int i = 0;
        while (i < value.length()) {
            int codePoint = value.codePointAt(i);
            String unit = escape(codePoint);
            if (out.length() + unit.length() > MAX_LENGTH) {
                return out.append(TRUNCATION_MARKER).toString();
            }
            out.append(unit);
            i += Character.charCount(codePoint);
        }
        return out.toString();
    }

    /**
     * {@code sanitize(value)} between double quotes, or the bare word {@code null} for a null value, so a log reader
     * can tell a null from the string "null" and a blank value stays visible.
     */
    public static String quote(String value) {
        return value == null ? "null" : '"' + sanitize(value) + '"';
    }

    private static String escape(int codePoint) {
        switch (codePoint) {
            case '\r':
                return "\\r";
            case '\n':
                return "\\n";
            case '\t':
                return "\\t";
            case '\\':
                return "\\\\";
            case '"':
                return "\\\"";
            default:
                break;
        }
        if (needsUnicodeEscape(codePoint)) {
            // One escape per UTF-16 unit, returned as one unit so truncation keeps or drops the pair whole.
            StringBuilder escaped = new StringBuilder(12);
            for (char unit : Character.toChars(codePoint)) {
                escaped.append(String.format(Locale.ROOT, "\\u%04X", (int) unit));
            }
            return escaped.toString();
        }
        return new String(Character.toChars(codePoint));
    }

    private static boolean needsUnicodeEscape(int codePoint) {
        if (Character.isISOControl(codePoint)) {
            return true;
        }
        int type = Character.getType(codePoint);
        return type == Character.LINE_SEPARATOR
                || type == Character.PARAGRAPH_SEPARATOR
                || type == Character.FORMAT
                || type == Character.SURROGATE; // only an unpaired surrogate reaches here as one code point
    }
}
