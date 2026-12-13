package com.assessment.waitlist.e2e;

import com.assessment.waitlist.http.HttpTestAuth;
import com.nimbusds.jwt.JWTClaimsSet;
import java.time.Duration;
import java.time.Instant;
import java.util.Date;
import java.util.List;

/**
 * Bearer tokens for the end-to-end suite (test-strategy 6.7): HS256, signed by the shared test signer
 * ({@link HttpTestAuth#sign}) with the stack's {@code AUTH_HMAC_SECRET}, {@code AUTH_ISSUER} and {@code AUTH_AUDIENCE},
 * which Compose passes from {@code .env}. Roles go in the plain {@code roles} claim: the e2e stack fixes
 * {@code AUTH_ROLES_CLAIM=roles}. Tokens and the secret are never printed or put in an assertion message.
 */
final class E2eTokens {
    private static final Duration TTL = Duration.ofMinutes(10);

    private E2eTokens() {
    }

    static String admin() {
        return token("e2e-admin", "ADMIN");
    }

    static String registrar() {
        return token("e2e-registrar", "REGISTRAR");
    }

    /** A LEARNER token whose subject is {@code learnerId}: the learner acting for themselves. */
    static String learner(String learnerId) {
        return token(learnerId, "LEARNER");
    }

    static String token(String subject, String... roles) {
        Instant now = Instant.now();
        return sign(subject, now, now.plus(TTL), roles);
    }

    /** Correctly signed, but expired ten minutes ago: well beyond the verifier's 60-second clock skew. */
    static String expired(String subject, String... roles) {
        Instant now = Instant.now();
        return sign(subject, now.minus(Duration.ofMinutes(20)), now.minus(Duration.ofMinutes(10)), roles);
    }

    private static String sign(String subject, Instant issuedAt, Instant expiresAt, String... roles) {
        String rolesClaim = E2eClient.env("AUTH_ROLES_CLAIM");
        if (!rolesClaim.equals("roles")) {
            throw new IllegalStateException("AUTH_ROLES_CLAIM must be roles for the end-to-end stack (docker-compose.yml)");
        }
        JWTClaimsSet claims = new JWTClaimsSet.Builder()
                .issuer(E2eClient.env("AUTH_ISSUER"))
                .audience(E2eClient.env("AUTH_AUDIENCE"))
                .subject(subject)
                .issueTime(Date.from(issuedAt))
                .expirationTime(Date.from(expiresAt))
                .claim(rolesClaim, List.of(roles))
                .build();
        return HttpTestAuth.sign(claims, E2eClient.env("AUTH_HMAC_SECRET"));
    }
}
