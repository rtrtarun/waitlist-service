package com.assessment.waitlist.security;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.nimbusds.jose.EncryptionMethod;
import com.nimbusds.jose.JOSEException;
import com.nimbusds.jose.JWEAlgorithm;
import com.nimbusds.jose.JWEHeader;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.JOSEObjectType;
import com.nimbusds.jose.JWSObject;
import com.nimbusds.jose.JWSSigner;
import com.nimbusds.jose.Payload;
import com.nimbusds.jose.crypto.DirectEncrypter;
import com.nimbusds.jose.crypto.ECDSASigner;
import com.nimbusds.jose.crypto.MACSigner;
import com.nimbusds.jose.crypto.RSASSASigner;
import com.nimbusds.jose.jwk.Curve;
import com.nimbusds.jose.jwk.ECKey;
import com.nimbusds.jose.jwk.JWK;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.OctetSequenceKey;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jose.jwk.gen.ECKeyGenerator;
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator;
import com.nimbusds.jose.jwk.source.JWKSetCacheRefreshEvaluator;
import com.nimbusds.jose.jwk.source.ImmutableJWKSet;
import com.nimbusds.jose.jwk.source.JWKSetBasedJWKSource;
import com.nimbusds.jose.jwk.source.JWKSetSource;
import com.nimbusds.jose.jwk.source.JWKSetSourceWrapper;
import com.nimbusds.jose.jwk.source.JWKSource;
import com.nimbusds.jose.jwk.source.RateLimitReachedException;
import com.nimbusds.jose.jwk.source.RateLimitedJWKSetSource;
import com.nimbusds.jose.jwk.source.RefreshAheadCachingJWKSetSource;
import com.nimbusds.jose.jwk.source.RetryingJWKSetSource;
import com.nimbusds.jose.jwk.source.URLBasedJWKSetSource;
import com.nimbusds.jose.proc.SecurityContext;
import com.nimbusds.jose.util.Base64URL;
import com.nimbusds.jose.util.DefaultResourceRetriever;
import com.nimbusds.jose.util.Resource;
import com.nimbusds.jose.util.ResourceRetriever;
import com.nimbusds.jwt.EncryptedJWT;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.PlainJWT;
import com.nimbusds.jwt.SignedJWT;
import java.io.IOException;
import java.net.URI;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

/** Security-design 10, JwtTokenVerifier cases, plus the attacker and concurrency cases. No network. */
class JwtTokenVerifierTest {
    private static final String ISS = "https://idp.test/realm";
    private static final String AUD = "waitlist-api";
    private static final SecureRandom RANDOM = new SecureRandom(); // declared before SECRET, which uses it
    private static final String SECRET = randomSecret(); // generated per run, never a fixed public string

    private static String randomSecret() {
        byte[] bytes = new byte[48];
        RANDOM.nextBytes(bytes);
        return Base64.getEncoder().encodeToString(bytes);
    }
    private static final URL JWKS_URL = url("https://idp.example.invalid/jwks.json");

    private static final RSAKey RSA = rsa("rsa-1");
    private static final RSAKey OTHER_RSA = rsa("rsa-1"); // same kid, different key: attacker
    private static final ECKey EC = ec("ec-1");

    private final JwtTokenVerifier hmac = JwtTokenVerifier.hmac(SECRET, ISS, AUD, null);
    private final JwtTokenVerifier jwks = inMemory(null, RSA, EC);

    // ------------------------------------------------------------------ helpers

    private static URL url(String s) {
        try {
            return URI.create(s).toURL();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static RSAKey rsa(String kid) {
        try {
            return new RSAKeyGenerator(2048).keyID(kid).generate();
        } catch (JOSEException e) {
            throw new IllegalStateException(e);
        }
    }

    private static ECKey ec(String kid) {
        try {
            return new ECKeyGenerator(Curve.P_256).keyID(kid).generate();
        } catch (JOSEException e) {
            throw new IllegalStateException(e);
        }
    }

    private static JwtTokenVerifier inMemory(String rolesClaim, JWK... keys) {
        List<JWK> publicKeys = new ArrayList<>();
        for (JWK k : keys) {
            publicKeys.add(k.isPrivate() ? k.toPublicJWK() : k);
        }
        return JwtTokenVerifier.withKeySource(new ImmutableJWKSet<>(new JWKSet(publicKeys)), ISS, AUD, rolesClaim);
    }

    /** Valid claims: iss, aud, sub, iat, exp in 5 minutes, roles [LEARNER]. */
    private static JWTClaimsSet.Builder claims() {
        Instant now = Instant.now();
        return new JWTClaimsSet.Builder()
                .issuer(ISS).audience(AUD).subject("s1")
                .issueTime(Date.from(now)).expirationTime(Date.from(now.plusSeconds(300)))
                .claim("roles", List.of("LEARNER"));
    }

    private static String hs256(JWTClaimsSet c) {
        return hs256(c, SECRET.getBytes(StandardCharsets.UTF_8));
    }

    private static String hs256(JWTClaimsSet c, byte[] key) {
        return sign(new SignedJWT(new JWSHeader(JWSAlgorithm.HS256), c), macSigner(key));
    }

    private static String rs256(RSAKey key, JWTClaimsSet c) {
        try {
            return sign(new SignedJWT(new JWSHeader.Builder(JWSAlgorithm.RS256).keyID(key.getKeyID()).build(), c),
                    new RSASSASigner(key));
        } catch (JOSEException e) {
            throw new IllegalStateException(e);
        }
    }

    private static String es256(ECKey key, JWTClaimsSet c) {
        try {
            return sign(new SignedJWT(new JWSHeader.Builder(JWSAlgorithm.ES256).keyID(key.getKeyID()).build(), c),
                    new ECDSASigner(key));
        } catch (JOSEException e) {
            throw new IllegalStateException(e);
        }
    }

    private static RSASSASigner rsaSigner(RSAKey key) {
        try {
            return new RSASSASigner(key);
        } catch (JOSEException e) {
            throw new IllegalStateException(e);
        }
    }

    private static MACSigner macSigner(byte[] key) {
        try {
            return new MACSigner(key);
        } catch (JOSEException e) {
            throw new IllegalStateException(e);
        }
    }

    private static String sign(SignedJWT jwt, JWSSigner signer) {
        try {
            jwt.sign(signer);
            return jwt.serialize();
        } catch (JOSEException e) {
            throw new IllegalStateException(e);
        }
    }

    /** HS256 over a raw JSON payload: valid base claims (no roles) plus extra raw members, e.g. JSON null. */
    private static String hs256Raw(String extraMembers) {
        return hs256Raw(claims(), extraMembers);
    }

    private static String hs256Raw(JWTClaimsSet.Builder claims, String extraMembers) {
        String base = claims.claim("roles", null).build().toString();
        String json = base.substring(0, base.length() - 1) + "," + extraMembers + "}";
        JWSObject jws = new JWSObject(new JWSHeader(JWSAlgorithm.HS256), new Payload(json));
        try {
            jws.sign(macSigner(SECRET.getBytes(StandardCharsets.UTF_8)));
        } catch (JOSEException e) {
            throw new IllegalStateException(e);
        }
        return jws.serialize();
    }

    private static String b64(String json) {
        return Base64URL.encode(json.getBytes(StandardCharsets.UTF_8)).toString();
    }

    private static String rejected(TokenVerifier verifier, String token) {
        AuthenticationException e = assertThrows(AuthenticationException.class, () -> verifier.verify(token));
        assertFalse(token != null && !token.isEmpty() && e.getMessage().contains(token), "message must not echo the token");
        return e.getMessage();
    }

    // ------------------------------------------------------------------ valid tokens

    @Test
    void validHs256() throws Exception {
        Principal p = hmac.verify(hs256(claims().build()));
        assertEquals("s1", p.subject());
        assertEquals(Set.of(Role.LEARNER), p.roles());
    }

    @Test
    void validRs256ViaInMemoryJwks() throws Exception {
        Principal p = jwks.verify(rs256(RSA, claims().claim("roles", List.of("REGISTRAR")).build()));
        assertEquals(new Principal("s1", Set.of(Role.REGISTRAR)), p);
    }

    @Test
    void validEs256ViaInMemoryJwks() throws Exception {
        assertEquals("s1", jwks.verify(es256(EC, claims().build())).subject());
    }

    @Test
    void audienceArrayContainingOurAudienceIsAccepted() throws Exception {
        assertEquals("s1", hmac.verify(hs256(claims().audience(List.of("other-api", AUD)).build())).subject());
    }

    @Test
    void multipleRolesAreParsedLenientlyAndUnknownNamesIgnored() throws Exception {
        Principal p = hmac.verify(hs256(claims()
                .claim("roles", List.of(" learner ", "Registrar", "offline_access", "", "ADMIN")).build()));
        assertEquals(Set.of(Role.LEARNER, Role.REGISTRAR, Role.ADMIN), p.roles());
    }

    @Test
    void lookAlikeRoleNamesGiveNoRoles() throws Exception {
        String token = hs256(claims().claim("roles", List.of("adm\u0131n", "regi\u017Ftrar", "\u0000ADMIN")).build());
        assertEquals(Set.of(), hmac.verify(token).roles());
        assertEquals(Set.of(), hmac.verify(hs256(claims().claim("roles", List.of("adm\u0131n")).build())).roles());
    }

    @Test
    void unknownRoleOnlyGivesNoRoles() throws Exception {
        assertEquals(Set.of(), hmac.verify(hs256(claims().claim("roles", List.of("SUPERUSER")).build())).roles());
    }

    @Test
    void subjectIsKeptExactly() throws Exception {
        assertEquals("Learner-A", hmac.verify(hs256(claims().subject("Learner-A").build())).subject());
    }

    // ------------------------------------------------------------------ time claims and skew

    @Test
    void expiredIsRejected() {
        Instant now = Instant.now();
        String token = hs256(claims().issueTime(Date.from(now.minusSeconds(600)))
                .expirationTime(Date.from(now.minusSeconds(120))).build());
        assertEquals("expired", rejected(hmac, token));
    }

    @Test
    void expiryWithinSixtySecondSkewIsAccepted() throws Exception {
        Instant now = Instant.now();
        String token = hs256(claims().issueTime(Date.from(now.minusSeconds(600)))
                .expirationTime(Date.from(now.minusSeconds(30))).build());
        assertEquals("s1", hmac.verify(token).subject());
    }

    @Test
    void notBeforeInTheFutureIsRejected() {
        String token = hs256(claims().notBeforeTime(Date.from(Instant.now().plusSeconds(120))).build());
        assertEquals("not yet valid", rejected(hmac, token));
    }

    @Test
    void notBeforeWithinSkewIsAccepted() throws Exception {
        String token = hs256(claims().notBeforeTime(Date.from(Instant.now().plusSeconds(30))).build());
        assertEquals("s1", hmac.verify(token).subject());
    }

    @Test
    void clockSkewBoundaryIsSixtySeconds() throws Exception {
        Instant now = Instant.now();
        Date issued = Date.from(now.minusSeconds(600));
        assertEquals("s1", hmac.verify(hs256(claims().issueTime(issued)
                .expirationTime(Date.from(now.minusSeconds(50))).build())).subject());
        assertEquals("expired", rejected(hmac, hs256(claims().issueTime(issued)
                .expirationTime(Date.from(now.minusSeconds(70))).build())));
        assertEquals("s1", hmac.verify(hs256(claims().notBeforeTime(Date.from(now.plusSeconds(50))).build()))
                .subject());
        assertEquals("not yet valid",
                rejected(hmac, hs256(claims().notBeforeTime(Date.from(now.plusSeconds(70))).build())));
    }

    @Test
    void missingExpIsRejected() {
        assertEquals("missing required claim", rejected(hmac, hs256(claims().expirationTime(null).build())));
    }

    @Test
    void missingIatIsRejected() {
        assertEquals("missing required claim", rejected(hmac, hs256(claims().issueTime(null).build())));
    }

    // ------------------------------------------------------------------ iss, aud, sub

    @Test
    void wrongIssuerIsRejectedWithoutEchoingIt() {
        String evil = "https://evil.test/\nINJECTED";
        String reason = rejected(hmac, hs256(claims().issuer(evil).build()));
        assertEquals("wrong issuer", reason);
        assertFalse(reason.contains("evil"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"https://IDP.test/realm", "https://idp.test/Realm", "https://idp.test/realm/",
            "https://idp.test/realm ", "https://idp.test"})
    void issuerMatchIsExactIncludingCaseAndTrailingSlash(String iss) {
        assertEquals("wrong issuer", rejected(hmac, hs256(claims().issuer(iss).build())));
    }

    @Test
    void missingIssuerIsRejected() {
        assertEquals("missing required claim", rejected(hmac, hs256(claims().issuer(null).build())));
    }

    @Test
    void wrongAudienceIsRejected() {
        assertEquals("wrong audience", rejected(hmac, hs256(claims().audience("another-api").build())));
    }

    @Test
    void missingAudienceIsRejected() {
        assertEquals("wrong audience", rejected(hmac, hs256(claims().audience((String) null).build())));
    }

    @Test
    void missingSubIsRejected() {
        assertEquals("missing required claim", rejected(hmac, hs256(claims().subject(null).build())));
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "\u0020", "\u0020\u0020\u0020", "\t", "\u00a0", "\u0020s1", "\ts1", "\u00a0s1",
            "s1\u0020", "s1\n", "s1\u00a0", "\u2003s1", "s1\u202f"})
    void blankOrPaddedSubIsRejected(String sub) {
        assertEquals("invalid subject", rejected(hmac, hs256(claims().subject(sub).build())));
    }

    @Test
    void nonStringSubIsRejected() {
        // Nimbus would turn 123 into "123"; the raw payload type is checked
        assertEquals("invalid subject", rejected(hmac, hs256Raw(claims().subject(null), "\"sub\":123")));
        assertEquals("invalid subject", rejected(hmac, hs256Raw(claims().subject(null), "\"sub\":1.5")));
        // other non-string types are refused by the claims parser itself
        assertEquals("malformed token", rejected(hmac, hs256Raw(claims().subject(null), "\"sub\":true")));
        assertEquals("malformed token", rejected(hmac, hs256Raw(claims().subject(null), "\"sub\":[\"s1\"]")));
    }

    @Test
    void innerCharactersOfSubAreKept() throws Exception {
        assertEquals("a b", hmac.verify(hs256(claims().subject("a b").build())).subject());
    }

    // ------------------------------------------------------------------ signature and algorithm

    @Test
    void algNoneIsRejected() {
        String plain = new PlainJWT(claims().build()).serialize(); // header.payload.
        assertEquals("token is not signed", rejected(hmac, plain));
        assertEquals("token is not signed", rejected(jwks, plain));
    }

    /**
     * "none" is parsed as an unsecured JWT, which allows no third part; other spellings are parsed as
     * an unknown JWS algorithm, outside every mode's list; an empty signature part does not parse.
     */
    @ParameterizedTest
    @CsvSource({
        "none, malformed token, token is not signed",
        "None, algorithm or key not accepted, malformed token",
        "NONE, algorithm or key not accepted, malformed token",
        "nOnE, algorithm or key not accepted, malformed token"
    })
    void algNoneVariantsWithASignatureAreRejected(String alg, String withSignature, String withoutSignature) {
        String[] real = hs256(claims().build()).split("\\.");
        String header = b64("{\"alg\":\"" + alg + "\"}");
        String forged = header + "." + real[1] + "." + real[2];
        assertEquals(withSignature, rejected(hmac, forged));
        assertEquals(withSignature, rejected(jwks, forged));
        assertEquals(withoutSignature, rejected(hmac, header + "." + real[1] + "."));
        assertEquals(withoutSignature, rejected(jwks, header + "." + real[1] + "."));
    }

    @Test
    void hs256TokenInJwksModeIsRejected() {
        assertEquals("algorithm or key not accepted", rejected(jwks, hs256(claims().build())));
    }

    @Test
    void keyConfusionRsaPublicKeyAsHmacSecretIsRejected() throws Exception {
        byte[] publicKeyBytes = RSA.toRSAPublicKey().getEncoded();
        String token = sign(new SignedJWT(new JWSHeader.Builder(JWSAlgorithm.HS256).keyID(RSA.getKeyID()).build(),
                claims().claim("roles", List.of("ADMIN")).build()), macSigner(publicKeyBytes));
        assertEquals("algorithm or key not accepted", rejected(jwks, token));
    }

    @Test
    void hs256RejectedInJwksModeEvenIfTheKeySetHoldsASymmetricKey() throws Exception {
        OctetSequenceKey oct = new OctetSequenceKey.Builder(SECRET.getBytes(StandardCharsets.UTF_8)).keyID("oct-1").build();
        JwtTokenVerifier verifier = inMemory(null, RSA, oct);
        String token = sign(new SignedJWT(new JWSHeader.Builder(JWSAlgorithm.HS256).keyID("oct-1").build(),
                claims().build()), macSigner(SECRET.getBytes(StandardCharsets.UTF_8)));
        assertEquals("algorithm or key not accepted", rejected(verifier, token));
    }

    @Test
    void hs256TokenWithAKidHeaderIsRejectedInHmacMode() {
        String token = sign(new SignedJWT(new JWSHeader.Builder(JWSAlgorithm.HS256).keyID("dev").build(),
                claims().build()), macSigner(SECRET.getBytes(StandardCharsets.UTF_8)));
        assertEquals("algorithm or key not accepted", rejected(hmac, token));
    }

    @Test
    void typAbsentOrJwtIsAccepted() throws Exception {
        assertEquals("s1", hmac.verify(hs256(claims().build())).subject()); // no typ
        String jwt = sign(new SignedJWT(new JWSHeader.Builder(JWSAlgorithm.HS256).type(JOSEObjectType.JWT).build(),
                claims().build()), macSigner(SECRET.getBytes(StandardCharsets.UTF_8)));
        assertEquals("s1", hmac.verify(jwt).subject());
    }

    @ParameterizedTest
    @ValueSource(strings = {"at+jwt", "application/at+jwt", "JOSE", "JOSE+JSON"})
    void otherTypIsRejected(String typ) {
        String token = sign(new SignedJWT(new JWSHeader.Builder(JWSAlgorithm.HS256).type(new JOSEObjectType(typ)).build(),
                claims().build()), macSigner(SECRET.getBytes(StandardCharsets.UTF_8)));
        assertEquals("type not accepted", rejected(hmac, token));
        String rs = sign(new SignedJWT(new JWSHeader.Builder(JWSAlgorithm.RS256).keyID(RSA.getKeyID())
                .type(new JOSEObjectType(typ)).build(), claims().build()), rsaSigner(RSA));
        assertEquals("type not accepted", rejected(jwks, rs));
    }

    @Test
    void unknownCriticalHeaderIsRejected() {
        JWSHeader header = new JWSHeader.Builder(JWSAlgorithm.HS256)
                .customParam("x-policy", "strict").criticalParams(Set.of("x-policy")).build();
        String token = sign(new SignedJWT(header, claims().build()), macSigner(SECRET.getBytes(StandardCharsets.UTF_8)));
        // Nimbus verifiers refuse to verify a signature whose crit names a parameter they do not understand
        assertEquals("invalid signature", rejected(hmac, token));
    }

    @Test
    void rs256TokenInHmacModeIsRejected() {
        assertEquals("algorithm or key not accepted", rejected(hmac, rs256(RSA, claims().build())));
    }

    @Test
    void otherAsymmetricAlgorithmsAreRejectedInJwksMode() throws Exception {
        String ps256 = sign(new SignedJWT(new JWSHeader.Builder(JWSAlgorithm.PS256).keyID(RSA.getKeyID()).build(),
                claims().build()), new RSASSASigner(RSA));
        assertEquals("algorithm or key not accepted", rejected(jwks, ps256));
    }

    @Test
    void tamperedHs256SignatureIsRejected() {
        String[] parts = hs256(claims().build()).split("\\.");
        String elevated = b64(claims().claim("roles", List.of("ADMIN")).build().toString());
        assertEquals("invalid signature", rejected(hmac, parts[0] + "." + elevated + "." + parts[2]));
        char c = parts[2].charAt(0);
        String flipped = (c == 'A' ? 'B' : 'A') + parts[2].substring(1);
        assertEquals("invalid signature", rejected(hmac, parts[0] + "." + parts[1] + "." + flipped));
        assertEquals("malformed token", rejected(hmac, parts[0] + "." + parts[1] + ".")); // signature stripped
    }

    @Test
    void wrongHmacSecretIsRejected() {
        byte[] other = "another-secret-another-secret-another-secret".getBytes(StandardCharsets.UTF_8);
        assertEquals("invalid signature", rejected(hmac, hs256(claims().build(), other)));
    }

    @Test
    void tamperedRs256SignatureIsRejected() {
        String[] parts = rs256(RSA, claims().build()).split("\\.");
        String elevated = b64(claims().claim("roles", List.of("ADMIN")).build().toString());
        assertEquals("invalid signature", rejected(jwks, parts[0] + "." + elevated + "." + parts[2]));
    }

    @Test
    void sameKidSignedByAnotherKeyIsRejected() {
        assertEquals("invalid signature", rejected(jwks, rs256(OTHER_RSA, claims().build())));
    }

    @Test
    void embeddedJwkHeaderWithUnknownKidIsNotTrusted() {
        RSAKey attacker = rsa("attacker");
        SignedJWT jwt = new SignedJWT(new JWSHeader.Builder(JWSAlgorithm.RS256)
                .keyID("attacker").jwk(attacker.toPublicJWK()).build(), claims().claim("roles", List.of("ADMIN")).build());
        assertEquals("algorithm or key not accepted", rejected(jwks, sign(jwt, rsaSigner(attacker))));
    }

    @Test
    void embeddedJwkHeaderIsNotTrusted() {
        RSAKey attacker = rsa("rsa-1"); // claims the trusted kid, ships its own public key
        SignedJWT jwt = new SignedJWT(new JWSHeader.Builder(JWSAlgorithm.RS256)
                .keyID("rsa-1").jwk(attacker.toPublicJWK()).build(), claims().claim("roles", List.of("ADMIN")).build());
        assertEquals("invalid signature", rejected(jwks, sign(jwt, rsaSigner(attacker))));
    }

    @Test
    void ecTokenWithoutMatchingKeyIsRejected() {
        JwtTokenVerifier rsaOnly = inMemory(null, RSA);
        assertEquals("algorithm or key not accepted", rejected(rsaOnly, es256(EC, claims().build())));
    }

    @Test
    void encryptedTokenIsRejected() throws Exception {
        EncryptedJWT jwe = new EncryptedJWT(new JWEHeader(JWEAlgorithm.DIR, EncryptionMethod.A256GCM), claims().build());
        jwe.encrypt(new DirectEncrypter(new byte[32]));
        assertEquals("token is not signed", rejected(hmac, jwe.serialize()));
    }

    @ParameterizedTest
    @ValueSource(strings = {"garbage", "a.b.c", "....", "eyJ.eyJ.sig", "Bearer x"})
    void malformedTokensAreRejected(String token) {
        assertEquals("malformed token", rejected(hmac, token));
        assertEquals("malformed token", rejected(jwks, token));
    }

    @Test
    void nullAndEmptyTokensAreRejected() {
        assertEquals("missing token", rejected(hmac, null));
        assertEquals("missing token", rejected(hmac, ""));
    }

    // ------------------------------------------------------------------ size and nesting

    @Test
    void tokenOfExactlyTheMaximumLengthIsAccepted() throws Exception {
        JWTClaimsSet.Builder builder = claims();
        String token = hs256(builder.claim("pad", "").build());
        // three claim bytes are four token characters: start just below the limit, then step by one byte
        for (int pad = (JwtTokenVerifier.MAX_TOKEN_LENGTH - token.length()) / 4 * 3 - 3;
                token.length() < JwtTokenVerifier.MAX_TOKEN_LENGTH; pad++) {
            token = hs256(builder.claim("pad", "x".repeat(pad)).build());
        }
        assertEquals(JwtTokenVerifier.MAX_TOKEN_LENGTH, token.length());
        assertEquals("s1", hmac.verify(token).subject());
        assertEquals("token too large", rejected(hmac, token + "x"));
    }

    @Test
    void tokenOverSixteenKilobytesIsRejectedEvenIfValidlySigned() throws Exception {
        String near = hs256(claims().claim("pad", "x".repeat(11_000)).build());
        assertTrue(near.length() < JwtTokenVerifier.MAX_TOKEN_LENGTH);
        assertEquals("s1", hmac.verify(near).subject());

        String over = hs256(claims().claim("pad", "x".repeat(13_000)).build());
        assertTrue(over.length() > JwtTokenVerifier.MAX_TOKEN_LENGTH);
        assertEquals("token too large", rejected(hmac, over));
    }

    @Test
    void deeplyNestedClaimsFailCleanly() {
        int depth = 5_000;
        String nested = "[".repeat(depth) + "]".repeat(depth);
        String header = b64("{\"alg\":\"HS256\"}");
        String payload = b64("{\"iss\":\"" + ISS + "\",\"sub\":\"s1\",\"x\":" + nested + "}");
        String token = header + "." + payload + "." + b64("forged-signature-forged-signature");
        assertTrue(token.length() <= JwtTokenVerifier.MAX_TOKEN_LENGTH);
        // nimbus-jose-jwt 10.x refuses excessive nesting while parsing the claims (CVE-2025-53864)
        assertEquals("malformed token", rejected(hmac, token));

        String nestedHeader = b64("{\"alg\":\"HS256\",\"x\":" + "[".repeat(2_000) + "]".repeat(2_000) + "}");
        String small = b64(claims().build().toString());
        assertEquals("malformed token", rejected(hmac, nestedHeader + "." + small + "." + b64("sig")));
    }

    @Test
    void validlySignedDeeplyNestedClaimsAreMalformed() {
        String nested = "[".repeat(1_000) + "]".repeat(1_000);
        assertEquals("malformed token", rejected(hmac, hs256Raw("\"x\":" + nested)));
    }

    @Test
    void deeplyNestedRolesPointerTargetIsStillJustAValue() throws Exception {
        JwtTokenVerifier verifier = JwtTokenVerifier.hmac(SECRET, ISS, AUD, "/a/b/c/d/e/f/g/h");
        Object value = List.of("ADMIN");
        for (String key : List.of("h", "g", "f", "e", "d", "c", "b")) {
            value = Map.of(key, value);
        }
        String token = hs256(claims().claim("a", value).build());
        assertEquals(Set.of(Role.ADMIN), verifier.verify(token).roles());
    }

    // ------------------------------------------------------------------ roles claim shapes

    @Test
    void rolesAbsentMeansNoRoles() throws Exception {
        assertEquals(Set.of(), hmac.verify(hs256(claims().claim("roles", null).build())).roles());
    }

    @Test
    void rolesJsonNullMeansNoRoles() throws Exception {
        assertEquals(Set.of(), hmac.verify(hs256Raw("\"roles\":null")).roles());
    }

    @Test
    void rolesAsStringIsRejected() {
        assertEquals("roles claim is not an array", rejected(hmac, hs256(claims().claim("roles", "ADMIN").build())));
    }

    @ParameterizedTest
    @ValueSource(strings = {"\"roles\":1", "\"roles\":true", "\"roles\":{\"ADMIN\":true}", "\"roles\":\"\""})
    void rolesOtherNonArrayValuesAreRejected(String member) {
        assertEquals("roles claim is not an array", rejected(hmac, hs256Raw(member)));
    }

    @ParameterizedTest
    @ValueSource(strings = {"\"roles\":[\"LEARNER\",null]", "\"roles\":[\"LEARNER\",1]",
            "\"roles\":[\"LEARNER\",[\"ADMIN\"]]", "\"roles\":[\"LEARNER\",{\"r\":\"ADMIN\"}]",
            "\"roles\":[\"LEARNER\",true]"})
    void rolesArrayWithNonStringElementIsRejected(String member) {
        assertEquals("roles claim has a non-string element", rejected(hmac, hs256Raw(member)));
    }

    @Test
    void emptyRolesArrayMeansNoRoles() throws Exception {
        assertEquals(Set.of(), hmac.verify(hs256Raw("\"roles\":[]")).roles());
    }

    @Test
    void nestedRolesViaJsonPointer() throws Exception {
        JwtTokenVerifier verifier = JwtTokenVerifier.hmac(SECRET, ISS, AUD, "/realm_access/roles");
        String token = hs256(claims().claim("roles", List.of("ADMIN"))
                .claim("realm_access", Map.of("roles", List.of("registrar", "uma_authorization"))).build());
        assertEquals(Set.of(Role.REGISTRAR), verifier.verify(token).roles(), "the top-level roles claim is not read");
    }

    @Test
    void jsonPointerWithMissingOrNonObjectStepMeansNoRoles() throws Exception {
        JwtTokenVerifier verifier = JwtTokenVerifier.hmac(SECRET, ISS, AUD, "/realm_access/roles");
        assertEquals(Set.of(), verifier.verify(hs256(claims().build())).roles());
        assertEquals(Set.of(), verifier.verify(hs256(claims().claim("realm_access", "x").build())).roles());
        assertEquals(Set.of(), verifier.verify(hs256Raw("\"realm_access\":null")).roles());
        assertEquals(Set.of(), verifier.verify(hs256(claims().claim("realm_access", Map.of()).build())).roles());
    }

    @Test
    void jsonPointerTargetStillMustBeAnArrayOfStrings() {
        JwtTokenVerifier verifier = JwtTokenVerifier.hmac(SECRET, ISS, AUD, "/realm_access/roles");
        String token = hs256(claims().claim("realm_access", Map.of("roles", "ADMIN")).build());
        assertEquals("roles claim is not an array", rejected(verifier, token));
        String mixed = hs256Raw("\"realm_access\":{\"roles\":[\"ADMIN\",null]}");
        assertEquals("roles claim has a non-string element", rejected(verifier, mixed));
    }

    @Test
    void jsonPointerEscapesAndArrayIndexes() throws Exception {
        JwtTokenVerifier slash = JwtTokenVerifier.hmac(SECRET, ISS, AUD, "/a~1b/c~0d");
        String token = hs256(claims().claim("a/b", Map.of("c~d", List.of("ADMIN"))).build());
        assertEquals(Set.of(Role.ADMIN), slash.verify(token).roles());

        JwtTokenVerifier first = JwtTokenVerifier.hmac(SECRET, ISS, AUD, "/groups/0");
        JwtTokenVerifier indexed = JwtTokenVerifier.hmac(SECRET, ISS, AUD, "/groups/1");
        String groups = hs256(claims().claim("groups", List.of(List.of("LEARNER"), List.of("ADMIN"))).build());
        assertEquals(Set.of(Role.LEARNER), first.verify(groups).roles(), "index 0 is inside the array");
        assertEquals(Set.of(Role.ADMIN), indexed.verify(groups).roles());
        JwtTokenVerifier outOfRange = JwtTokenVerifier.hmac(SECRET, ISS, AUD, "/groups/2");
        assertEquals(Set.of(), outOfRange.verify(groups).roles());
        JwtTokenVerifier leadingZero = JwtTokenVerifier.hmac(SECRET, ISS, AUD, "/groups/01");
        assertEquals(Set.of(), leadingZero.verify(groups).roles());
    }

    @Test
    void namespacedUrlClaimName() throws Exception {
        String claim = "https://example.com/roles";
        JwtTokenVerifier verifier = JwtTokenVerifier.hmac(SECRET, ISS, AUD, claim);
        String token = hs256(claims().claim("roles", null).claim(claim, List.of("ADMIN")).build());
        assertEquals(Set.of(Role.ADMIN), verifier.verify(token).roles());
    }

    @Test
    void colonClaimName() throws Exception {
        JwtTokenVerifier verifier = JwtTokenVerifier.hmac(SECRET, ISS, AUD, "cognito:groups");
        String token = hs256(claims().claim("cognito:groups", List.of("Registrar")).build());
        assertEquals(Set.of(Role.REGISTRAR), verifier.verify(token).roles());
    }

    @ParameterizedTest
    @ValueSource(strings = {"/realm_access/~2roles", "/realm_access/roles~", "/~", "/a~b", " roles", "roles "})
    void invalidRolesClaimIsRejectedAtConstruction(String rolesClaim) {
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> JwtTokenVerifier.hmac(SECRET, ISS, AUD, rolesClaim));
        assertEquals("Invalid configuration: rolesClaim has an invalid value.", e.getMessage());
        Map<String, String> env = hmacEnv();
        env.put("AUTH_ROLES_CLAIM", rolesClaim);
        IllegalArgumentException fromEnv = assertThrows(IllegalArgumentException.class,
                () -> JwtTokenVerifier.fromConfig(env));
        assertEquals("Invalid configuration: AUTH_ROLES_CLAIM has an invalid value.", fromEnv.getMessage());
    }

    @ParameterizedTest
    @ValueSource(strings = {"iss", "sub", "aud", "exp", "nbf", "iat", "jti", "/sub", "/aud/0", "/iss/roles", "/jti"})
    void rolesClaimStartingAtARegisteredClaimIsRejectedAtConstruction(String rolesClaim) {
        Map<String, String> env = hmacEnv();
        env.put("AUTH_ROLES_CLAIM", rolesClaim);
        IllegalArgumentException fromEnv = assertThrows(IllegalArgumentException.class,
                () -> JwtTokenVerifier.fromConfig(env));
        assertEquals("Invalid configuration: AUTH_ROLES_CLAIM must not start at a registered claim"
                + " (iss, sub, aud, exp, nbf, iat, jti).", fromEnv.getMessage());
        assertThrows(IllegalArgumentException.class, () -> JwtTokenVerifier.hmac(SECRET, ISS, AUD, rolesClaim));
    }

    @ParameterizedTest
    @ValueSource(strings = {"/realm_access/sub", "/roles/iss", "subject", "Sub", "iss2", "/data/exp"})
    void registeredClaimNamesDeeperInThePathOrOnlyAsPrefixesAreAllowed(String rolesClaim) {
        JwtTokenVerifier.hmac(SECRET, ISS, AUD, rolesClaim);
    }

    @Test
    void rolesClaimNullOrBlankMeansDefault() throws Exception {
        String token = hs256(claims().build());
        assertEquals(Set.of(Role.LEARNER), JwtTokenVerifier.hmac(SECRET, ISS, AUD, " ").verify(token).roles());
        assertEquals(Set.of(Role.LEARNER), JwtTokenVerifier.hmac(SECRET, ISS, AUD, "roles").verify(token).roles());
    }

    // ------------------------------------------------------------------ construction and fromConfig

    @Test
    void secretShorterThan32BytesIsRejectedAtConstruction() {
        String secret31 = "x".repeat(31);
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> JwtTokenVerifier.hmac(secret31, ISS, AUD, null));
        assertFalse(e.getMessage().contains(secret31));
        JwtTokenVerifier.hmac("x".repeat(32), ISS, AUD, null); // exactly 32 bytes is enough
        JwtTokenVerifier.hmac("\u00e9".repeat(16), ISS, AUD, null); // 16 chars, 32 UTF-8 bytes

        Map<String, String> env = hmacEnv();
        env.put("AUTH_HMAC_SECRET", secret31);
        IllegalArgumentException fromEnv = assertThrows(IllegalArgumentException.class,
                () -> JwtTokenVerifier.fromConfig(env));
        assertEquals("Invalid configuration: AUTH_HMAC_SECRET must be at least 32 bytes.", fromEnv.getMessage());
    }

    @Test
    void fromConfigHmacModeVerifiesTokens() throws Exception {
        JwtTokenVerifier verifier = JwtTokenVerifier.fromConfig(hmacEnv());
        assertEquals("s1", verifier.verify(hs256(claims().build())).subject());
        assertFalse(verifier.toString().contains(SECRET));
        assertTrue(verifier.toString().contains("HMAC"));
    }

    @Test
    void fromConfigHmacModeHonoursRolesClaim() throws Exception {
        Map<String, String> env = hmacEnv();
        env.put("AUTH_ROLES_CLAIM", "/realm_access/roles");
        String token = hs256(claims().claim("realm_access", Map.of("roles", List.of("ADMIN"))).build());
        assertEquals(Set.of(Role.ADMIN), JwtTokenVerifier.fromConfig(env).verify(token).roles());
    }

    @Test
    void fromConfigJwksModeBuildsWithoutNetworkAndRejectsHs256() {
        Map<String, String> env = baseEnv();
        env.put("AUTH_JWKS_URL", "https://idp.example.invalid/.well-known/jwks.json?tenant=secret-ish");
        JwtTokenVerifier verifier = JwtTokenVerifier.fromConfig(env);
        assertTrue(verifier.toString().contains("JWKS"));
        assertFalse(verifier.toString().contains("idp.example.invalid"));
        assertEquals("algorithm or key not accepted", rejected(verifier, hs256(claims().build())));
    }

    @ParameterizedTest
    @ValueSource(strings = {"http://idp.example/jwks.json", "file:///etc/passwd", "file:jwks.json",
            "ftp://idp.example/jwks.json", "jar:file:/x.jar!/jwks.json", "https://", "https:///jwks.json",
            "not a url", "/jwks.json", "idp.example/jwks.json", "https://exa mple.com/jwks"})
    void fromConfigRejectsNonHttpsOrMalformedJwksUrls(String url) {
        Map<String, String> env = baseEnv();
        env.put("AUTH_JWKS_URL", url);
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> JwtTokenVerifier.fromConfig(env));
        assertEquals("Invalid configuration: AUTH_JWKS_URL must be an absolute https:// URL.", e.getMessage());
        assertThrows(IllegalArgumentException.class, () -> JwtTokenVerifier.jwks(url, ISS, AUD, null));
    }

    @Test
    void fromConfigMissingIssuer() {
        Map<String, String> env = hmacEnv();
        env.remove("AUTH_ISSUER");
        assertConfigError(env, "Invalid configuration: AUTH_ISSUER is required.");
        env.put("AUTH_ISSUER", "  ");
        assertConfigError(env, "Invalid configuration: AUTH_ISSUER is required.");
    }

    @ParameterizedTest
    @ValueSource(strings = {"AUTH_ISSUER", "AUTH_AUDIENCE"})
    void fromConfigRejectsIssuerOrAudienceWithSurroundingWhitespace(String variable) {
        for (String padded : List.of(" x", "x ", "\tx", "x\n")) {
            Map<String, String> env = hmacEnv();
            env.put(variable, padded.replace("x", env.get(variable)));
            assertConfigError(env, "Invalid configuration: " + variable + " has an invalid value.");
        }
        assertThrows(IllegalArgumentException.class, () -> JwtTokenVerifier.hmac(SECRET, ISS + " ", AUD, null));
        assertThrows(IllegalArgumentException.class, () -> JwtTokenVerifier.hmac(SECRET, ISS, " " + AUD, null));
    }

    @Test
    void fromConfigMissingAudience() {
        Map<String, String> env = hmacEnv();
        env.remove("AUTH_AUDIENCE");
        assertConfigError(env, "Invalid configuration: AUTH_AUDIENCE is required.");
    }

    @Test
    void fromConfigBothModes() {
        Map<String, String> env = hmacEnv();
        env.put("AUTH_JWKS_URL", "https://idp.example.invalid/jwks.json");
        assertConfigError(env, "Invalid configuration: set exactly one of AUTH_JWKS_URL or AUTH_HMAC_SECRET.");
    }

    @Test
    void fromConfigNeitherMode() {
        assertConfigError(baseEnv(), "Invalid configuration: set exactly one of AUTH_JWKS_URL or AUTH_HMAC_SECRET.");
        Map<String, String> blank = baseEnv();
        blank.put("AUTH_HMAC_SECRET", " ");
        blank.put("AUTH_JWKS_URL", "");
        assertConfigError(blank, "Invalid configuration: set exactly one of AUTH_JWKS_URL or AUTH_HMAC_SECRET.");
    }

    @Test
    void fromConfigMessagesNeverContainValues() {
        Map<String, String> env = hmacEnv();
        env.put("AUTH_JWKS_URL", "http://leak.example/jwks?k=v");
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> JwtTokenVerifier.fromConfig(env));
        assertFalse(e.getMessage().contains(SECRET));
        assertFalse(e.getMessage().contains("leak.example"));
    }

    @Test
    void factoriesRejectBlankIssuerOrAudience() {
        assertThrows(IllegalArgumentException.class, () -> JwtTokenVerifier.hmac(SECRET, " ", AUD, null));
        assertThrows(IllegalArgumentException.class, () -> JwtTokenVerifier.hmac(SECRET, ISS, null, null));
        assertThrows(IllegalArgumentException.class, () -> JwtTokenVerifier.hmac(null, ISS, AUD, null));
    }

    private static void assertConfigError(Map<String, String> env, String message) {
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> JwtTokenVerifier.fromConfig(env));
        assertEquals(message, e.getMessage());
    }

    private static Map<String, String> baseEnv() {
        Map<String, String> env = new HashMap<>();
        env.put("AUTH_ISSUER", ISS);
        env.put("AUTH_AUDIENCE", AUD);
        return env;
    }

    private static Map<String, String> hmacEnv() {
        Map<String, String> env = baseEnv();
        env.put("AUTH_HMAC_SECRET", SECRET);
        return env;
    }

    // ------------------------------------------------------------------ JWKS fetching (stubbed, no network)

    @Test
    void jwksRetrieverHasTimeoutsAndSizeLimitFromTheDesign() {
        DefaultResourceRetriever retriever = JwtTokenVerifier.jwksRetriever();
        assertEquals(2_000, retriever.getConnectTimeout());
        assertEquals(2_000, retriever.getReadTimeout());
        assertEquals(50 * 1024, retriever.getSizeLimit());
    }

    /** The production key source's wrappers, outermost first. */
    private static List<Object> chainOf(JWKSource<SecurityContext> source) {
        JWKSetSource<?> s = ((JWKSetBasedJWKSource<?>) assertInstanceOf(JWKSetBasedJWKSource.class, source))
                .getJWKSetSource();
        List<Object> chain = new ArrayList<>();
        while (true) {
            chain.add(s);
            if (s instanceof JWKSetSourceWrapper<?> wrapper) {
                s = wrapper.getSource();
            } else {
                return chain;
            }
        }
    }

    @Test
    void jwksSourceIsCachedRateLimitedAndRetrying() {
        List<Object> chain = chainOf(JwtTokenVerifier.remoteKeySource(JWKS_URL, new CountingRetriever(RSA)));
        // outermost first: cache (refresh-ahead) -> rate limit -> retry -> URL fetch
        RefreshAheadCachingJWKSetSource<?> cache = assertInstanceOf(RefreshAheadCachingJWKSetSource.class, chain.get(0));
        RateLimitedJWKSetSource<?> limit = assertInstanceOf(RateLimitedJWKSetSource.class, chain.get(1));
        assertInstanceOf(RetryingJWKSetSource.class, chain.get(2));
        assertInstanceOf(URLBasedJWKSetSource.class, chain.get(3));
        assertEquals(4, chain.size());
        assertEquals(30_000, limit.getMinTimeInterval());
        assertEquals(300_000, cache.getTimeToLive());
        assertEquals(15_000, cache.getCacheRefreshTimeout());
    }

    /**
     * Pins Nimbus's rate-limit semantics on the configured source, with explicit clock values: a window
     * opens at the first upstream call made at or after the previous window's end and lasts 30 s; it
     * admits that call plus one more. Later calls in the window fail at once without a fetch. Idle time
     * does not bank calls.
     */
    @Test
    void rateLimitedSourceAdmitsTwoUpstreamCallsPerThirtySecondWindow() throws Exception {
        CountingRetriever retriever = new CountingRetriever(RSA);
        RateLimitedJWKSetSource<?> limit = assertInstanceOf(RateLimitedJWKSetSource.class,
                chainOf(JwtTokenVerifier.remoteKeySource(JWKS_URL, retriever)).get(1));
        JWKSetCacheRefreshEvaluator force = JWKSetCacheRefreshEvaluator.forceRefresh();
        long t0 = 1_000_000L;

        limit.getJWKSet(force, t0, null);              // opens window [t0, t0 + 30 s)
        limit.getJWKSet(force, t0 + 1, null);          // second call admitted
        assertThrows(RateLimitReachedException.class, () -> limit.getJWKSet(force, t0 + 2, null));
        assertThrows(RateLimitReachedException.class, () -> limit.getJWKSet(force, t0 + 29_999, null));
        assertEquals(2, retriever.calls.get());

        limit.getJWKSet(force, t0 + 30_000, null);     // window ended: a new one opens here
        limit.getJWKSet(force, t0 + 59_999, null);
        assertThrows(RateLimitReachedException.class, () -> limit.getJWKSet(force, t0 + 59_999, null));
        assertEquals(4, retriever.calls.get());

        limit.getJWKSet(force, t0 + 500_000, null);    // after a long idle gap: still only two
        limit.getJWKSet(force, t0 + 500_001, null);
        assertThrows(RateLimitReachedException.class, () -> limit.getJWKSet(force, t0 + 500_002, null));
        assertEquals(6, retriever.calls.get());
    }

    @Test
    void unknownKidFloodGetsOneRefreshAfterTheInitialLoadThenNoFetches() throws Exception {
        CountingRetriever retriever = new CountingRetriever(RSA);
        JwtTokenVerifier verifier = remote(retriever);
        assertEquals("s1", verifier.verify(rs256(RSA, claims().build())).subject());
        assertEquals(1, retriever.calls.get());

        for (int i = 0; i < 25; i++) {
            RSAKey random = new RSAKey.Builder(RSA).keyID(UUID.randomUUID().toString()).build();
            String reason = rejected(verifier, rs256(random, claims().build()));
            // the first one uses the window's second call (a real refresh); the rest are refused unfetched
            assertEquals(i == 0 ? "algorithm or key not accepted" : "unknown signing key", reason);
        }
        assertEquals(2, retriever.calls.get(), "initial load plus one refresh in the same window");
        // the cached keys still serve valid traffic during the flood
        assertEquals("s1", verifier.verify(rs256(RSA, claims().build())).subject());
        assertEquals(2, retriever.calls.get());
    }

    @Test
    void jkuAndX5uHeadersNeverRedirectTheKeyFetch() throws Exception {
        CountingRetriever retriever = new CountingRetriever(RSA);
        JwtTokenVerifier verifier = remote(retriever);
        RSAKey attacker = rsa("rsa-1");
        URI evil = URI.create("https://attacker.example.invalid/keys.json");
        JWTClaimsSet admin = claims().claim("roles", List.of("ADMIN")).build();

        String jku = sign(new SignedJWT(new JWSHeader.Builder(JWSAlgorithm.RS256).keyID("rsa-1").jwkURL(evil).build(),
                admin), rsaSigner(attacker));
        assertEquals("invalid signature", rejected(verifier, jku));
        String x5u = sign(new SignedJWT(new JWSHeader.Builder(JWSAlgorithm.RS256).keyID("rsa-1").x509CertURL(evil)
                .build(), admin), rsaSigner(attacker));
        assertEquals("invalid signature", rejected(verifier, x5u));
        // an unknown kid next to jku forces a refresh, from the configured URL only
        String unknownKid = sign(new SignedJWT(new JWSHeader.Builder(JWSAlgorithm.RS256).keyID("attacker-kid")
                .jwkURL(evil).x509CertURL(evil).build(), admin), rsaSigner(attacker));
        assertEquals("algorithm or key not accepted", rejected(verifier, unknownKid));

        assertEquals(List.of(JWKS_URL.toString(), JWKS_URL.toString()), retriever.urls);
    }

    @Test
    void unknownKidTriggersRefreshThatPicksUpARotatedKey() throws Exception {
        RSAKey rotated = rsa("rsa-2");
        CountingRetriever retriever = new CountingRetriever(RSA);
        JwtTokenVerifier verifier = remote(retriever);
        assertEquals("s1", verifier.verify(rs256(RSA, claims().build())).subject());
        retriever.keys = List.of(RSA.toPublicJWK(), rotated.toPublicJWK());
        assertEquals("s1", verifier.verify(rs256(rotated, claims().build())).subject());
        assertEquals(2, retriever.calls.get());
    }

    @Test
    void fetchFailureIsRetriedOnce() throws Exception {
        CountingRetriever retriever = new CountingRetriever(RSA);
        retriever.failuresLeft.set(1);
        assertEquals("s1", remote(retriever).verify(rs256(RSA, claims().build())).subject());
        assertEquals(2, retriever.calls.get());
    }

    @Test
    void persistentFetchFailureIsAnAuthenticationFailure() {
        CountingRetriever retriever = new CountingRetriever(RSA);
        retriever.failuresLeft.set(Integer.MAX_VALUE);
        assertEquals("signing keys unavailable", rejected(remote(retriever), rs256(RSA, claims().build())));
        assertEquals(2, retriever.calls.get(), "one attempt plus one retry");
    }

    @Test
    void concurrentColdStartFetchesKeysOnce() throws Exception {
        CountingRetriever retriever = new CountingRetriever(RSA);
        retriever.delayMillis = 100;
        JwtTokenVerifier verifier = remote(retriever);
        String token = rs256(RSA, claims().build());
        List<Principal> results = runConcurrently(16, () -> verifier.verify(token));
        assertEquals(16, results.size());
        results.forEach(p -> assertEquals("s1", p.subject()));
        assertEquals(1, retriever.calls.get());
    }

    @Test
    void sharedVerifierIsSafeUnderConcurrentUse() throws Exception {
        String learner = hs256(claims().build());
        String admin = hs256(claims().subject("boss").claim("roles", List.of("ADMIN")).build());
        String forged = hs256(claims().build(), "forged-forged-forged-forged-forged!".getBytes(StandardCharsets.UTF_8));
        AtomicInteger counter = new AtomicInteger();
        List<Principal> results = runConcurrently(8, () -> {
            for (int i = 0; i < 200; i++) {
                assertEquals(new Principal("s1", Set.of(Role.LEARNER)), hmac.verify(learner));
                assertEquals(new Principal("boss", Set.of(Role.ADMIN)), hmac.verify(admin));
                assertThrows(AuthenticationException.class, () -> hmac.verify(forged));
                counter.incrementAndGet();
            }
            return hmac.verify(learner);
        });
        assertEquals(8, results.size());
        assertEquals(1_600, counter.get());
    }

    private static JwtTokenVerifier remote(ResourceRetriever retriever) {
        return JwtTokenVerifier.withKeySource(JwtTokenVerifier.remoteKeySource(JWKS_URL, retriever), ISS, AUD, null);
    }

    private static <T> List<T> runConcurrently(int threads, Callable<T> task) throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        try {
            CountDownLatch start = new CountDownLatch(1);
            List<Future<T>> futures = new ArrayList<>();
            for (int i = 0; i < threads; i++) {
                futures.add(pool.submit(() -> {
                    start.await();
                    return task.call();
                }));
            }
            start.countDown();
            List<T> results = new ArrayList<>();
            for (Future<T> f : futures) {
                results.add(f.get(30, TimeUnit.SECONDS));
            }
            return results;
        } finally {
            pool.shutdownNow();
        }
    }

    /** Serves a JWKS document from memory and counts fetches; can fail or be slow on demand. */
    private static final class CountingRetriever implements ResourceRetriever {
        final AtomicInteger calls = new AtomicInteger();
        final AtomicInteger failuresLeft = new AtomicInteger();
        final List<String> urls = new CopyOnWriteArrayList<>();
        volatile List<JWK> keys;
        volatile long delayMillis;

        CountingRetriever(JWK... keys) {
            List<JWK> publicKeys = new ArrayList<>();
            for (JWK k : keys) {
                publicKeys.add(k.toPublicJWK());
            }
            this.keys = publicKeys;
        }

        @Override
        public Resource retrieveResource(URL url) throws IOException {
            calls.incrementAndGet();
            urls.add(url.toString());
            if (delayMillis > 0) {
                try {
                    Thread.sleep(delayMillis);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IOException("interrupted");
                }
            }
            if (failuresLeft.getAndUpdate(n -> n > 0 ? n - 1 : 0) > 0) {
                throw new IOException("simulated fetch failure");
            }
            return new Resource(new JWKSet(keys).toString(), "application/json");
        }
    }
}
