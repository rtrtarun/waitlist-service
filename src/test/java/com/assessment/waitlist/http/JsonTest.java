package com.assessment.waitlist.http;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.assessment.waitlist.model.DropResult;
import com.assessment.waitlist.model.DropStatus;
import com.assessment.waitlist.model.EnrollResult;
import com.assessment.waitlist.model.EnrollStatus;
import com.assessment.waitlist.model.Learner;
import com.assessment.waitlist.model.OfferingSnapshot;
import com.assessment.waitlist.model.OfferingSummary;
import com.assessment.waitlist.model.WaitlistPage;
import java.util.List;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class JsonTest {

    @Test
    void quoteEscapesQuoteAndBackslash() {
        assertEquals("\"a\\\"b\"", Json.quote("a\"b"));
        assertEquals("\"a\\\\b\"", Json.quote("a\\b"));
    }

    @Test
    void quoteUsesShortEscapesForNewlineReturnTab() {
        assertEquals("\"a\\nb\"", Json.quote("a\nb"));
        assertEquals("\"\\r\"", Json.quote("\r"));
        assertEquals("\"\\t\"", Json.quote("\t"));
    }

    @ParameterizedTest
    @ValueSource(ints = {0, 1, 7, 8, 11, 12, 14, 27, 31})
    void quoteEscapesOtherControlCharactersAsLowercaseUnicode(int cp) {
        assertEquals("\"\\u" + String.format("%04x", cp) + "\"", Json.quote(String.valueOf((char) cp)));
    }

    @Test
    void everyControlCharacterBelow0x20IsEscaped() {
        for (int c = 0; c < 0x20; c++) {
            String out = Json.quote(String.valueOf((char) c));
            for (int i = 0; i < out.length(); i++) {
                assertEquals(false, out.charAt(i) < 0x20, "raw control char in output for U+" + c);
            }
        }
    }

    @Test
    void quoteKeepsNonBmpAndNonAsciiCharactersLiteral() {
        String grin = new String(Character.toChars(0x1F600));
        assertEquals("\"" + grin + "\"", Json.quote(grin));
        assertEquals("\"\u00e9\"", Json.quote("\u00e9"));
        assertEquals("\"\u007f\"", Json.quote("\u007f"));
    }

    @Test
    void awkwardIdsProduceExactJson() {
        assertEquals("{\"learnerId\":\"a\\\"b\",\"completedCourses\":[]}",
                Json.learner(new Learner("a\"b", Set.of())));
        assertEquals("[\"a\\\\b\",\"a\\nb\"]", Json.array(List.of("a\\b", "a\nb")));
    }

    @Test
    void emptyArrayAndErrorShape() {
        assertEquals("[]", Json.array(List.of()));
        assertEquals("{\"type\":\"urn:waitlist:problem:bad-request\",\"title\":\"T\",\"status\":400,"
                + "\"detail\":\"m\\\"x\",\"code\":\"BAD_REQUEST\"}", Json.problem(400, "T", "BAD_REQUEST", "m\"x"));
    }

    @Test
    void enrollResultExactStringWithAndWithoutPosition() {
        assertEquals("{\"status\":\"WAITLISTED\",\"learnerId\":\"a\",\"waitlistPosition\":2,"
                        + "\"missingPrerequisites\":[],\"reason\":\"r\"}",
                Json.enrollResult(new EnrollResult(EnrollStatus.WAITLISTED, "a", Optional.of(2), Set.of(), "r")));
        assertEquals("{\"status\":\"PREREQUISITE_NOT_MET\",\"learnerId\":\"a\",\"waitlistPosition\":null,"
                        + "\"missingPrerequisites\":[\"CS1\",\"CS2\"],\"reason\":\"\"}",
                Json.enrollResult(new EnrollResult(EnrollStatus.PREREQUISITE_NOT_MET, "a", Optional.empty(),
                        Set.of("CS2", "CS1"), "")));
    }

    @Test
    void dropResultExactString() {
        assertEquals("{\"status\":\"DROPPED\",\"learnerId\":\"a\",\"promotedLearnerId\":\"b\","
                        + "\"skippedLearnerIds\":[\"c\"],\"reason\":\"\"}",
                Json.dropResult(new DropResult(DropStatus.DROPPED, "a", Optional.of("b"), List.of("c"), "")));
        assertEquals("{\"status\":\"NOT_ENROLLED\",\"learnerId\":\"a\",\"promotedLearnerId\":null,"
                        + "\"skippedLearnerIds\":[],\"reason\":\"\"}",
                Json.dropResult(new DropResult(DropStatus.NOT_ENROLLED, "a", Optional.empty(), List.of(), "")));
    }

    @Test
    void snapshotExactString() {
        assertEquals("{\"offeringId\":\"CS201\",\"capacity\":2,\"availableSeats\":1,"
                        + "\"enrolledIds\":[\"a\"],\"waitlistIds\":[\"b\",\"c\"]}",
                Json.snapshot(new OfferingSnapshot("CS201", 2, List.of("a"), List.of("b", "c"), 1)));
    }

    @Test
    void waitlistPageExactStringWithAndWithoutCursor() {
        assertEquals("{\"learnerIds\":[\"a\\nb\",\"c\"],\"nextAfter\":9223372036854775807}",
                Json.waitlistPage(WaitlistPage.of(List.of("a\nb", "c"), OptionalLong.of(Long.MAX_VALUE))));
        assertEquals("{\"learnerIds\":[],\"nextAfter\":null}", Json.waitlistPage(WaitlistPage.of(List.of(),
                OptionalLong.empty())));
    }

    @Test
    void summaryExactStringCarriesCountsOnly() {
        assertEquals("{\"offeringId\":\"CS201\",\"capacity\":3,\"enrolledCount\":2,\"waitlistedCount\":7,"
                + "\"availableSeats\":1}", Json.summary(new OfferingSummary("CS201", 3, 2, 7)));
    }
}
