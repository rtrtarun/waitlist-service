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
import com.nimbusds.jose.jwk.source.CachingJWKSetSource;
import com.nimbusds.jose.jwk.source.ImmutableJWKSet;
import com.nimbusds.jose.jwk.source.JWKSetBasedJWKSource;
import com.nimbusds.jose.jwk.source.JWKSetSource;
import com.nimbusds.jose.jwk.source.JWKSetSourceWrapper;
import com.nimbusds.jose.jwk.source.JWKSource;
import com.nimbusds.jose.jwk.source.RateLimitedJWKSetSource;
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
import java.time.Instant;
import java.util.ArrayList;
import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** Security-design 10, JwtTokenVerifier cases, plus the attacker and concurrency cases. No network. */
class JwtTokenVerifierTest {
    private static final String ISS = "https://idp.test/realm";
    private static final String AUD = "waitlist-api";
    private static final String SECRET = "0123456789abcdef0123456789abcdef-test-only"; // 42 bytes, test only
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
        String base = claims().claim("roles", null).build().toString();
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
    @ValueSource(strings = {"", " ", "   ", "\t", " s1", "s1 ", "s1\n", " s1"})
    void blankOrPaddedSubIsRejected(String sub) {
        assertThrows(AuthenticationException.class, () -> hmac.verify(hs256(claims().subject(sub).build())));
    }

    // ------------------------------------------------------------------ signature and algorithm

    @Test
    void algNoneIsRejected() {
        String plain = new PlainJWT(claims().build()).serialize(); // header.payload.
        assertEquals("token is not signed", rejected(hmac, plain));
        assertEquals("token is not signed", rejected(jwks, plain));
    }

    @ParameterizedTest
    @ValueSource(strings = {"none", "None", "NONE", "nOnE"})
    void algNoneVariantsWithASignatureAreRejected(String alg) {
        String real = hs256(claims().build());
        String forged = b64("{\"alg\":\"" + alg + "\"}") + real.substring(real.indexOf('.'));
        rejected(hmac, forged);
        rejected(jwks, forged);
        rejected(hmac, b64("{\"alg\":\"" + alg + "\"}") + "." + real.split("\\.")[1] + ".");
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
        rejected(verifier, token);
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
    void embeddedJwkHeaderIsNotTrusted() {
        RSAKey attacker = rsa("attacker");
        SignedJWT jwt = new SignedJWT(new JWSHeader.Builder(JWSAlgorithm.RS256)
                .keyID("attacker").jwk(attacker.toPublicJWK()).build(), claims().claim("roles", List.of("ADMIN")).build());
        try {
            String token = sign(jwt, new RSASSASigner(attacker));
            assertEquals("algorithm or key not accepted", rejected(jwks, token));
        } catch (JOSEException e) {
            throw new IllegalStateException(e);
        }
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
        rejected(hmac, token);
        rejected(jwks, token);
    }

    @Test
    void nullAndEmptyTokensAreRejected() {
        assertEquals("missing token", rejected(hmac, null));
        assertEquals("missing token", rejected(hmac, ""));
    }

    // ------------------------------------------------------------------ size and nesting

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
        assertEquals("invalid signature", rejected(hmac, token));

        String nestedHeader = b64("{\"alg\":\"HS256\",\"x\":" + nested + "}");
        rejected(hmac, nestedHeader + "." + payload + "." + b64("sig"));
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

        JwtTokenVerifier indexed = JwtTokenVerifier.hmac(SECRET, ISS, AUD, "/groups/1");
        String groups = hs256(claims().claim("groups", List.of(List.of("LEARNER"), List.of("ADMIN"))).build());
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
        JwtTokenVerifier.hmac("é".repeat(16), ISS, AUD, null); // 16 chars, 32 UTF-8 bytes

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

    @Test
    void jwksSourceIsCachedRateLimitedAndRetrying() {
        JWKSource<SecurityContext> source = JwtTokenVerifier.remoteKeySource(JWKS_URL, new CountingRetriever(RSA));
        JWKSetSource<?> s = ((JWKSetBasedJWKSource<?>) assertInstanceOf(JWKSetBasedJWKSource.class, source))
                .getJWKSetSource();
        List<Object> chain = new ArrayList<>();
        while (true) {
            chain.add(s);
            if (s instanceof JWKSetSourceWrapper<?> wrapper) {
                s = wrapper.getSource();
            } else {
                break;
            }
        }
        // outermost first: cache -> rate limit -> retry -> URL fetch
        CachingJWKSetSource<?> cache = assertInstanceOf(CachingJWKSetSource.class, chain.get(0));
        RateLimitedJWKSetSource<?> limit = assertInstanceOf(RateLimitedJWKSetSource.class, chain.get(1));
        assertInstanceOf(RetryingJWKSetSource.class, chain.get(2));
        assertInstanceOf(URLBasedJWKSetSource.class, chain.get(3));
        assertEquals(4, chain.size());
        assertEquals(30_000, limit.getMinTimeInterval());
        assertTrue(cache.getTimeToLive() > limit.getMinTimeInterval());
    }

    @Test
    void unknownKidFloodCausesAtMostOneRefreshPerWindow() throws Exception {
        CountingRetriever retriever = new CountingRetriever(RSA);
        JwtTokenVerifier verifier = remote(retriever);
        assertEquals("s1", verifier.verify(rs256(RSA, claims().build())).subject());
        assertEquals(1, retriever.calls.get());

        for (int i = 0; i < 25; i++) {
            RSAKey random = new RSAKey.Builder(RSA).keyID(UUID.randomUUID().toString()).build();
            rejected(verifier, rs256(random, claims().build()));
        }
        assertEquals(2, retriever.calls.get(), "initial load plus one rate-limited refresh");
        // the cached keys still serve valid traffic during the flood
        assertEquals("s1", verifier.verify(rs256(RSA, claims().build())).subject());
        assertEquals(2, retriever.calls.get());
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
            assertEquals(JWKS_URL.toString(), url.toString());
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
