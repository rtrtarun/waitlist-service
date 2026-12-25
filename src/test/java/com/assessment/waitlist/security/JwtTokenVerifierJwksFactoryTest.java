package com.assessment.waitlist.security;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.lang.reflect.Method;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;

/** T-08c: the public JWKS factory and the claim-failure fallback reason. No network access. */
class JwtTokenVerifierJwksFactoryTest {

    @Test
    void jwksFactoryBuildsAJwksModeVerifierWithoutFetchingKeys() {
        JwtTokenVerifier verifier = JwtTokenVerifier.jwks(
                "https://idp.example.invalid/jwks.json", "https://issuer.example", "waitlist", null);

        assertEquals("JwtTokenVerifier[mode=JWKS, issuer=https://issuer.example]", verifier.toString());
    }

    /**
     * The fallback is defensive: every message the current Nimbus claims verifier produces for this
     * configuration has its own reason, so no token reaches it and the private method is called directly.
     */
    @ParameterizedTest
    @NullSource
    @ValueSource(strings = {"", "some message a later library version might use"})
    void unrecognisedClaimFailureMapsToAFixedReason(String message) throws Exception {
        Method claimFailure = JwtTokenVerifier.class.getDeclaredMethod("claimFailure", String.class);
        claimFailure.setAccessible(true);

        assertEquals("claims rejected", claimFailure.invoke(null, message));
    }
}
