package com.assessment.waitlist.http;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

import com.assessment.waitlist.http.WaitlistHttpServer.Paging;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.junit.jupiter.api.Test;

/**
 * H2-01: the waitlist query parser is syntax only. Every value it cannot read becomes -1, which the domain rejects
 * after the permission check; the range (limit 1 to 100) is not checked here.
 */
class PagingParametersTest {

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = {"", "&", "&&", "foo=bar", "LIMIT=0&AFTER=-1", "limitx=3", "xafter=3"})
    void absentParametersTakeTheDefaults(String query) {
        assertEquals(new Paging(0, WaitlistHttpServer.DEFAULT_PAGE_LIMIT), WaitlistHttpServer.paging(query));
        assertEquals(50, WaitlistHttpServer.DEFAULT_PAGE_LIMIT);
    }

    @Test
    void plainDecimalValuesAreRead() {
        assertEquals(new Paging(17, 3), WaitlistHttpServer.paging("after=17&limit=3"));
        assertEquals(new Paging(17, 3), WaitlistHttpServer.paging("limit=3&foo=x&after=17"));
        assertEquals(new Paging(0, 100), WaitlistHttpServer.paging("after=0&limit=100"));
        assertEquals(new Paging(5, 7), WaitlistHttpServer.paging("after=0005&limit=007"));
        assertEquals(new Paging(Long.MAX_VALUE, 50), WaitlistHttpServer.paging("after=9223372036854775807"));
        assertEquals(new Paging(9, 4), WaitlistHttpServer.paging("%61fter=%39&lim%69t=4"), "names and values are decoded");
    }

    @Test
    void outOfRangeNumbersPassThroughForTheDomainToReject() {
        assertEquals(new Paging(0, 0), WaitlistHttpServer.paging("limit=0"));
        assertEquals(new Paging(0, 101), WaitlistHttpServer.paging("limit=101"));
        assertEquals(new Paging(0, Integer.MAX_VALUE), WaitlistHttpServer.paging("limit=2147483647"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "-1", "+1", " 1", "1 ", "1.0", "1e2", "0x10", "abc", "%2B1", "%201", "%D9%A5",
            "%EF%BC%95", "2147483648", "9223372036854775808", "99999999999999999999", "00000000000000000001", "1,2",
            "%00", "1%0A"})
    void anUnreadableValueBecomesMinusOne(String value) {
        // %D9%A5 and %EF%BC%95 are non-ASCII digits that Long.parseLong would accept.
        assertEquals(-1, WaitlistHttpServer.paging("limit=" + value).limit(), "limit=" + value);
        if (!value.equals("2147483648")) { // fits a long: a large but readable cursor
            assertEquals(-1, WaitlistHttpServer.paging("after=" + value).after(), "after=" + value);
        }
    }

    @Test
    void aParameterWithoutValueIsUnreadable() {
        assertEquals(new Paging(-1, 50), WaitlistHttpServer.paging("after"));
        assertEquals(new Paging(0, -1), WaitlistHttpServer.paging("limit"));
    }

    @Test
    void aRepeatedParameterIsUnreadableEvenWhenTheValuesAgree() {
        assertEquals(-1, WaitlistHttpServer.paging("limit=5&limit=5").limit());
        assertEquals(-1, WaitlistHttpServer.paging("limit=5&limit=6").limit());
        assertEquals(-1, WaitlistHttpServer.paging("limit=5&limit=6&limit=5").limit());
        assertEquals(-1, WaitlistHttpServer.paging("after=1&after=1").after());
        assertEquals(-1, WaitlistHttpServer.paging("after=1&%61fter=2").after(), "repetition is judged after decoding");
        assertEquals(new Paging(-1, 3), WaitlistHttpServer.paging("after=1&limit=3&after=2"));
    }

    @Test
    void theDetailTextIsFixedAndNamesTheBounds() {
        String d = WaitlistHttpServer.INVALID_PAGING_DETAIL;
        assertEquals("Invalid paging parameters: after must be an integer of 0 or more and limit an integer from 1 to"
                + " 100, each given at most once.", d);
        assertFalse(d.contains("%") || d.contains("{"));
    }
}
