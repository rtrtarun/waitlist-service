package com.assessment.waitlist.security;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jwt.SignedJWT;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.text.ParseException;
import java.time.Clock;
import java.time.Duration;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** Security-design 4.6: the development token tool, and that its tokens pass the real verifier. */
class DevTokenCliTest {
    private static final String ISS = "https://issuer.test";
    private static final String AUD = "waitlist-api";
    private static final SecureRandom RANDOM = new SecureRandom(); // declared before SECRET, which uses it
    private static final String SECRET = randomSecret(); // generated per run, never a fixed public string

    private static String randomSecret() {
        byte[] bytes = new byte[48];
        RANDOM.nextBytes(bytes);
        return Base64.getEncoder().encodeToString(bytes);
    }

    private static Map<String, String> env() {
        Map<String, String> env = new HashMap<>();
        env.put("AUTH_ISSUER", ISS);
        env.put("AUTH_AUDIENCE", AUD);
        env.put("AUTH_HMAC_SECRET", SECRET);
        return env;
    }

    /** Output of one {@link DevTokenCli#run} call. */
    private record Run(int code, String out, String err) {
        String token() {
            return out.strip();
        }
    }

    private static Run run(Map<String, String> env, String... args) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        int code = DevTokenCli.run(args, env, Clock.systemUTC(),
                new PrintStream(out, true, StandardCharsets.UTF_8), new PrintStream(err, true, StandardCharsets.UTF_8));
        return new Run(code, out.toString(StandardCharsets.UTF_8), err.toString(StandardCharsets.UTF_8));
    }

    // ------------------------------------------------------------------ minted tokens are accepted

    @Test
    void tokenMintedByTheCliIsAcceptedByTheVerifierBuiltFromTheSameConfiguration() throws Exception {
        Run r = run(env(), "ada", "LEARNER");
        assertEquals(0, r.code());
        assertEquals("", r.err());

        Principal p = JwtTokenVerifier.fromConfig(env()).verify(r.token());
        assertEquals("ada", p.subject());
        assertEquals(Set.of(Role.LEARNER), p.roles());
    }

    @Test
    void standardOutputHoldsOnlyTheTokenOnOneLine() {
        Run r = run(env(), "ada", "LEARNER");
        assertTrue(r.out().endsWith(System.lineSeparator()));
        assertFalse(r.token().isEmpty());
        assertFalse(r.token().contains("\n") || r.token().contains(" "));
        assertEquals(3, r.token().split("\\.").length);
    }

    @Test
    void severalRolesAreCaseInsensitiveAndDeduplicated() throws Exception {
        Run r = run(env(), "root", "registrar,admin,learner,ADMIN");
        assertEquals(0, r.code());
        assertEquals(Set.of(Role.REGISTRAR, Role.ADMIN, Role.LEARNER),
                JwtTokenVerifier.fromConfig(env()).verify(r.token()).roles());
        assertEquals(3, SignedJWT.parse(r.token()).getJWTClaimsSet().getStringListClaim("roles").size());
    }

    @Test
    void headerIsHs256WithoutKidAndClaimsAreTheConfiguredOnes() throws ParseException {
        SignedJWT jwt = SignedJWT.parse(run(env(), "ada", "LEARNER").token());
        assertEquals(JWSAlgorithm.HS256, jwt.getHeader().getAlgorithm());
        assertNull(jwt.getHeader().getKeyID());
        assertEquals(ISS, jwt.getJWTClaimsSet().getIssuer());
        assertEquals(List.of(AUD), jwt.getJWTClaimsSet().getAudience());
        assertEquals("ada", jwt.getJWTClaimsSet().getSubject());
        assertTrue(jwt.getJWTClaimsSet().getIssueTime() != null);
    }

    @Test
    void defaultLifetimeIsSixtyMinutesAndTheThirdArgumentOverridesIt() throws ParseException {
        assertEquals(Duration.ofMinutes(60), lifetime(run(env(), "ada", "LEARNER").token()));
        assertEquals(Duration.ofMinutes(1), lifetime(run(env(), "ada", "LEARNER", "1").token()));
        assertEquals(Duration.ofMinutes(5), lifetime(run(env(), "ada", "LEARNER", "5").token()));
        assertEquals(Duration.ofMinutes(1440), lifetime(run(env(), "ada", "LEARNER", "1440").token()));
    }

    private static Duration lifetime(String token) throws ParseException {
        var claims = SignedJWT.parse(token).getJWTClaimsSet();
        return Duration.ofMillis(claims.getExpirationTime().getTime() - claims.getIssueTime().getTime());
    }

    @Test
    void tokenFollowsAConfiguredPlainRolesClaimName() throws Exception {
        Map<String, String> env = env();
        env.put("AUTH_ROLES_CLAIM", "cognito:groups");
        Run r = run(env, "ada", "REGISTRAR");
        assertEquals(0, r.code());
        assertEquals(Set.of(Role.REGISTRAR), JwtTokenVerifier.fromConfig(env).verify(r.token()).roles());
        // a verifier that looks at the default claim sees no roles
        assertEquals(Set.of(), JwtTokenVerifier.fromConfig(env()).verify(r.token()).roles());
    }

    @Test
    void tokenFollowsAConfiguredJsonPointerRolesClaim() throws Exception {
        Map<String, String> env = env();
        env.put("AUTH_ROLES_CLAIM", "/realm_access/roles");
        Run r = run(env, "ada", "ADMIN,LEARNER");
        assertEquals(0, r.code());
        assertEquals(Set.of(Role.ADMIN, Role.LEARNER), JwtTokenVerifier.fromConfig(env).verify(r.token()).roles());
    }

    @Test
    void tokenIsRejectedByVerifiersWithAnotherSecretIssuerOrAudience() {
        String token = run(env(), "ada", "LEARNER").token();
        assertThrows(AuthenticationException.class,
                () -> JwtTokenVerifier.hmac(SECRET + "-other", ISS, AUD, null).verify(token));
        assertThrows(AuthenticationException.class, () -> JwtTokenVerifier.hmac(SECRET, ISS + "/x", AUD, null).verify(token));
        assertThrows(AuthenticationException.class, () -> JwtTokenVerifier.hmac(SECRET, ISS, "other", null).verify(token));
    }

    @Test
    void mintIsUsableInProcessWithARealTimeClock() throws Exception {
        // the self-check inside mint uses the wall clock, so the clock must be near real time
        String token = DevTokenCli.mint(env(), "ada", Set.of(Role.LEARNER), Duration.ofMinutes(2), Clock.systemUTC());
        assertEquals("ada", JwtTokenVerifier.fromConfig(env()).verify(token).subject());
    }

    @Test
    void mintEnforcesTheLifetimeBoundsItself() throws Exception {
        Set<Role> roles = Set.of(Role.LEARNER);
        for (Duration bad : new Duration[] {null, Duration.ZERO, Duration.ofSeconds(59), Duration.ofMinutes(-5),
                Duration.ofMinutes(1441), Duration.ofDays(365)}) {
            IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                    () -> DevTokenCli.mint(env(), "ada", roles, bad, Clock.systemUTC()));
            assertTrue(e.getMessage().contains("ttl"));
            assertFalse(e.getMessage().contains(SECRET));
        }
        // both ends are accepted
        for (Duration ok : new Duration[] {Duration.ofMinutes(1), Duration.ofMinutes(1440)}) {
            assertEquals("ada", JwtTokenVerifier.fromConfig(env())
                    .verify(DevTokenCli.mint(env(), "ada", roles, ok, Clock.systemUTC())).subject());
        }
    }

    // ------------------------------------------------------------------ configuration errors (exit 1)

    @Test
    void refusesToRunWithoutTheSecret() {
        Map<String, String> env = env();
        env.remove("AUTH_HMAC_SECRET");
        Run r = run(env, "ada", "LEARNER");
        assertEquals(1, r.code());
        assertEquals("", r.out());
        assertTrue(r.err().contains("AUTH_HMAC_SECRET"));
    }

    @Test
    void blankSecretCountsAsMissing() {
        Map<String, String> env = env();
        env.put("AUTH_HMAC_SECRET", "   ");
        Run r = run(env, "ada", "LEARNER");
        assertEquals(1, r.code());
        assertTrue(r.err().contains("AUTH_HMAC_SECRET"));
    }

    @Test
    void refusesAShortSecretAndNeverEchoesIt() {
        Map<String, String> env = env();
        env.put("AUTH_HMAC_SECRET", "short-secret-value");
        Run r = run(env, "ada", "LEARNER");
        assertEquals(1, r.code());
        assertEquals("", r.out());
        assertTrue(r.err().contains("AUTH_HMAC_SECRET"));
        assertFalse(r.err().contains("short-secret-value"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"AUTH_ISSUER", "AUTH_AUDIENCE"})
    void refusesWhenIssuerOrAudienceIsMissing(String variable) {
        Map<String, String> env = env();
        env.remove(variable);
        Run r = run(env, "ada", "LEARNER");
        assertEquals(1, r.code());
        assertEquals("", r.out());
        assertTrue(r.err().contains(variable));
    }

    @Test
    void refusesAProductionStyleConfigurationWithAJwksUrl() {
        Map<String, String> env = env();
        env.put("AUTH_JWKS_URL", "https://idp.example.invalid/jwks.json");
        Run r = run(env, "ada", "LEARNER");
        assertEquals(1, r.code());
        assertEquals("", r.out());
        assertTrue(r.err().contains("AUTH_JWKS_URL") && r.err().contains("AUTH_HMAC_SECRET"));
        assertFalse(r.err().contains(SECRET));
    }

    @Test
    void refusesAnInvalidRolesClaimPointer() {
        Map<String, String> env = env();
        env.put("AUTH_ROLES_CLAIM", "/bad~2escape");
        Run r = run(env, "ada", "LEARNER");
        assertEquals(1, r.code());
        assertTrue(r.err().contains("AUTH_ROLES_CLAIM"));
    }

    @Test
    void refusesARolesClaimThatStartsAtARegisteredClaim() {
        Map<String, String> env = env();
        env.put("AUTH_ROLES_CLAIM", "sub");
        Run r = run(env, "ada", "LEARNER");
        assertEquals(1, r.code());
        assertEquals("", r.out());
        assertTrue(r.err().contains("AUTH_ROLES_CLAIM"));
    }

    // ------------------------------------------------------------------ usage errors (exit 2)

    @Test
    void wrongArgumentCountPrintsUsageAndNoToken() {
        for (String[] args : new String[][] {{}, {"ada"}, {"ada", "LEARNER", "5", "extra"}}) {
            Run r = run(env(), args);
            assertEquals(2, r.code());
            assertEquals("", r.out());
            assertTrue(r.err().contains("Usage:"));
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"STUDENT", "LEARNER,", ",LEARNER", "LEARNER,,ADMIN", "", " ", "LEARN3R", "LEARNER ADMIN"})
    void badRoleListIsAUsageError(String roles) {
        Run r = run(env(), "ada", roles);
        assertEquals(2, r.code());
        assertEquals("", r.out());
        assertTrue(r.err().contains("Invalid role list"));
        assertTrue(r.err().contains("Usage:"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"0", "-1", "1441", "abc", "", "1.5", "99999999999"})
    void badLifetimeIsAUsageError(String ttl) {
        Run r = run(env(), "ada", "LEARNER", ttl);
        assertEquals(2, r.code());
        assertEquals("", r.out());
        assertTrue(r.err().contains("Invalid ttlMinutes"));
        assertTrue(r.err().contains("Usage:"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"", " ", " ada", "ada ", "\tada", "\u00a0ada", "ada\u00a0", "\u00a0", "\u2003ada"})
    void blankOrPaddedSubjectIsAUsageError(String subject) {
        Run r = run(env(), subject, "LEARNER");
        assertEquals(2, r.code());
        assertEquals("", r.out());
        assertTrue(r.err().contains("Invalid subject"));
    }

    @Test
    void subjectWithAnInnerSpaceIsAccepted() throws Exception {
        Run r = run(env(), "ada lovelace", "LEARNER");
        assertEquals(0, r.code());
        assertEquals("ada lovelace", JwtTokenVerifier.fromConfig(env()).verify(r.token()).subject());
    }

    @Test
    void errorOutputNeverContainsTheSecret() {
        for (String[] args : new String[][] {{}, {"ada", "NOPE"}, {"ada", "LEARNER", "0"}, {" ", "LEARNER"}}) {
            Run r = run(env(), args);
            assertFalse(r.err().contains(SECRET));
            assertFalse(r.out().contains(SECRET));
        }
    }
}
