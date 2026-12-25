package com.assessment.waitlist.http;

import com.assessment.waitlist.api.CourseOfferingService;
import com.assessment.waitlist.api.LearnerRegistry;
import com.assessment.waitlist.security.JwtTokenVerifier;
import com.assessment.waitlist.security.SecuredWaitlistService;
import com.assessment.waitlist.security.TokenVerifier;
import com.nimbusds.jose.JOSEException;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.MACSigner;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.time.Instant;
import java.util.Base64;
import java.util.Date;
import java.util.List;

/**
 * Test support: real HS256 tokens and a real verifier, so HTTP tests exercise the production authentication path.
 * Public only for {@link #sign}, which the end-to-end token helper reuses with the stack's shared secret (test-strategy 6.7).
 */
public final class HttpTestAuth {
    private static final SecureRandom RANDOM = new SecureRandom(); // declared before SECRET, which uses it
    static final String SECRET = randomSecret(); // generated per run, never a fixed public string

    private static String randomSecret() {
        byte[] bytes = new byte[48];
        RANDOM.nextBytes(bytes);
        return Base64.getEncoder().encodeToString(bytes);
    }
    static final String ISS = "https://issuer.test";
    static final String AUD = "waitlist-api";

    private HttpTestAuth() {
    }

    static TokenVerifier verifier() {
        return JwtTokenVerifier.hmac(SECRET, ISS, AUD, null);
    }

    static SecuredWaitlistService secured(CourseOfferingService service, LearnerRegistry registry) {
        return new SecuredWaitlistService(service, registry);
    }

    /** A valid token for {@code subject} with the given role names (strings, so tests can pass unknown roles). */
    static String token(String subject, String... roles) {
        Instant now = Instant.now();
        return sign(new JWTClaimsSet.Builder().issuer(ISS).audience(AUD).subject(subject)
                .issueTime(Date.from(now)).expirationTime(Date.from(now.plusSeconds(300)))
                .claim("roles", List.of(roles)).build(), SECRET);
    }

    static String admin() {
        return token("admin-1", "ADMIN");
    }

    /** Signs {@code claims} with HS256 under {@code secret} (UTF-8 bytes); the header carries {@code alg} only. */
    public static String sign(JWTClaimsSet claims, String secret) {
        try {
            SignedJWT jwt = new SignedJWT(new JWSHeader(JWSAlgorithm.HS256), claims);
            jwt.sign(new MACSigner(secret.getBytes(StandardCharsets.UTF_8)));
            return jwt.serialize();
        } catch (JOSEException e) {
            throw new IllegalStateException(e);
        }
    }
}
