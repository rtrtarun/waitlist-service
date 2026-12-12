package com.assessment.waitlist.security;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

class LogSanitizerTest {
    private static final String MARKER = LogSanitizer.TRUNCATION_MARKER;

    private static String ch(int codePoint) {
        return new String(Character.toChars(codePoint));
    }

    private static void assertSingleLine(String s) {
        assertFalse(s.contains("\n"), "contains LF");
        assertFalse(s.contains("\r"), "contains CR");
        assertFalse(s.contains(ch(0x2028)), "contains LINE SEPARATOR");
        assertFalse(s.contains(ch(0x2029)), "contains PARAGRAPH SEPARATOR");
        assertFalse(s.contains(ch(0x85)), "contains NEL");
    }

    @Test
    void plainIdsAreUnchanged() {
        assertEquals("s1", LogSanitizer.sanitize("s1"));
        assertEquals("a b+c/d", LogSanitizer.sanitize("a b+c/d"));
        assertEquals("", LogSanitizer.sanitize(""));
        assertEquals("caf" + ch(0xE9), LogSanitizer.sanitize("caf" + ch(0xE9)));
        assertEquals(ch(0x1F600), LogSanitizer.sanitize(ch(0x1F600)), "a valid surrogate pair is kept");
    }

    @Test
    void escapesCarriageReturnNewlineAndTab() {
        assertEquals("a\\rb", LogSanitizer.sanitize("a\rb"));
        assertEquals("a\\nb", LogSanitizer.sanitize("a\nb"));
        assertEquals("a\\tb", LogSanitizer.sanitize("a\tb"));
        String crlf = LogSanitizer.sanitize("x\r\nINFO forged line");
        assertEquals("x\\r\\nINFO forged line", crlf);
        assertSingleLine(crlf);
    }

    @Test
    void escapesOtherIsoControlCharacters() {
        assertEquals("a\\u0000b", LogSanitizer.sanitize("a" + ch(0x00) + "b"));
        assertEquals("\\u001B[31m", LogSanitizer.sanitize(ch(0x1B) + "[31m"), "terminal escape sequences");
        assertEquals("\\u0008", LogSanitizer.sanitize(ch(0x08)));
        assertEquals("\\u000B\\u000C", LogSanitizer.sanitize(ch(0x0B) + ch(0x0C)));
        assertEquals("\\u007F", LogSanitizer.sanitize(ch(0x7F)));
        assertEquals("a\\u0085b", LogSanitizer.sanitize("a" + ch(0x85) + "b"), "NEL (C1 control)");
        assertEquals("\\u009F", LogSanitizer.sanitize(ch(0x9F)));
    }

    @Test
    void escapesUnicodeLineBreaksFormatCharactersAndLoneSurrogates() {
        assertEquals("a\\u2028b\\u2029c", LogSanitizer.sanitize("a" + ch(0x2028) + "b" + ch(0x2029) + "c"));
        assertEquals("a\\u202Eb", LogSanitizer.sanitize("a" + ch(0x202E) + "b"), "bidi override");
        assertEquals("a\\u200Bb", LogSanitizer.sanitize("a" + ch(0x200B) + "b"), "zero-width space");
        assertEquals("\\uFEFFa", LogSanitizer.sanitize(ch(0xFEFF) + "a"), "byte order mark");
        assertEquals("a\\uD800b", LogSanitizer.sanitize("a" + (char) 0xD800 + "b"), "unpaired high surrogate");
        assertEquals("\\uDC00", LogSanitizer.sanitize(String.valueOf((char) 0xDC00)), "unpaired low surrogate");
    }

    @Test
    void escapesSupplementaryFormatCharactersPerUtf16Unit() {
        // U+E0041 TAG LATIN CAPITAL LETTER A (invisible, format) is the UTF-16 pair DB40 DC41.
        assertEquals("a\\uDB40\\uDC41b", LogSanitizer.sanitize("a" + ch(0xE0041) + "b"));
        // Not the ambiguous five-digit form, which would read as U+E004 followed by "1".
        assertFalse(LogSanitizer.sanitize(ch(0xE0041)).contains("\\uE0041"));
        assertEquals("\\uDB40\\uDC01", LogSanitizer.sanitize(ch(0xE0001)), "LANGUAGE TAG");
    }

    @Test
    void truncationNeverSplitsTheEscapedPairOfASupplementaryCodePoint() {
        String tag = ch(0xE0041);
        // 116 + 12 = 128 fits exactly.
        assertEquals("x".repeat(116) + "\\uDB40\\uDC41", LogSanitizer.sanitize("x".repeat(116) + tag));
        // 117 + 12 = 129: the whole twelve-character escape is dropped, not half of it.
        assertEquals("x".repeat(117) + MARKER, LogSanitizer.sanitize("x".repeat(117) + tag));
    }

    @Test
    void escapesBackslashAndQuoteSoTheEscapedFormIsUnambiguous() {
        assertEquals("a\\\\b", LogSanitizer.sanitize("a\\b"));
        assertEquals("a\\\"b", LogSanitizer.sanitize("a\"b"));
        // A literal backslash followed by n must not look like an escaped newline.
        assertNotEquals(LogSanitizer.sanitize("a\nb"), LogSanitizer.sanitize("a\\nb"));
        assertEquals("a\\\\nb", LogSanitizer.sanitize("a\\nb"));
    }

    @Test
    void nullAndQuoting() {
        assertEquals("null", LogSanitizer.sanitize(null));
        assertEquals("null", LogSanitizer.quote(null));
        assertEquals("\"null\"", LogSanitizer.quote("null"), "the string null differs from a null value");
        assertEquals("\"\"", LogSanitizer.quote(""));
        assertEquals("\" a \"", LogSanitizer.quote(" a "), "surrounding whitespace stays visible");
        assertEquals("\"b\\\" outcome=ENROLLED\"", LogSanitizer.quote("b\" outcome=ENROLLED"),
                "a quote inside the value cannot close the field");
    }

    @Test
    void keepsValuesUpToTheLimit() {
        String exact = "x".repeat(LogSanitizer.MAX_LENGTH);
        assertEquals(128, LogSanitizer.MAX_LENGTH);
        assertEquals(exact, LogSanitizer.sanitize(exact));
    }

    @Test
    void truncatesOverLongValuesWithAMarker() {
        assertEquals("x".repeat(128) + MARKER, LogSanitizer.sanitize("x".repeat(129)));
        String huge = LogSanitizer.sanitize("y".repeat(100_000));
        assertEquals(128 + MARKER.length(), huge.length());
        assertTrue(huge.endsWith(MARKER));
    }

    @Test
    void truncationCountsEscapedCharacters() {
        String newlines = LogSanitizer.sanitize("\n".repeat(100));
        assertEquals("\\n".repeat(64) + MARKER, newlines);
        assertSingleLine(newlines);
    }

    @Test
    void truncationNeverSplitsAnEscapeSequence() {
        // 127 characters, then a two-character escape that would make 129.
        assertEquals("x".repeat(127) + MARKER, LogSanitizer.sanitize("x".repeat(127) + "\nmore"));
        // A six-character escape that does not fit.
        assertEquals("x".repeat(125) + MARKER, LogSanitizer.sanitize("x".repeat(125) + ch(0x00)));
        // No dangling backslash before the marker (it would escape whatever follows in the log line).
        String quoteAtEdge = LogSanitizer.sanitize("x".repeat(127) + "\"z");
        assertEquals("x".repeat(127) + MARKER, quoteAtEdge);
    }

    @Test
    void truncationNeverSplitsASurrogatePair() {
        String emoji = ch(0x1F600);
        assertEquals("x".repeat(127) + MARKER, LogSanitizer.sanitize("x".repeat(127) + emoji));
        assertEquals("x".repeat(126) + emoji, LogSanitizer.sanitize("x".repeat(126) + emoji));
    }
}
