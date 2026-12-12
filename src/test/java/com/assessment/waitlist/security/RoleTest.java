package com.assessment.waitlist.security;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** Role.parse: lenient on whitespace and ASCII case, strict on everything else (security-design 4.4). */
class RoleTest {
    @Test
    void asciiNamesMatchIgnoringCaseAndSurroundingWhitespace() {
        assertEquals(Optional.of(Role.LEARNER), Role.parse("learner"));
        assertEquals(Optional.of(Role.REGISTRAR), Role.parse("\tRegistrar\n"));
        assertEquals(Optional.of(Role.ADMIN), Role.parse("\u2003aDmIn\u2003"));
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "adm\u0131n",      // dotless i: toUpperCase gives ADMIN
        "regi\u017Ftrar",  // long s: toUpperCase gives REGISTRAR
        "\u0000ADMIN",     // control character, kept by strip() but removed by trim()
        "ADMIN\u0000",
        "AD MIN", "ADMIN1", "ADMIN_", "\uFF21DMIN", // fullwidth A
        "", "   "
    })
    void nonAsciiLookAlikesControlCharactersAndOtherTextGiveNoRole(String claim) {
        assertEquals(Optional.empty(), Role.parse(claim));
    }
}
