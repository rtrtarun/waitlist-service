package com.assessment.waitlist.security;

import com.nimbusds.jose.JOSEException;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.KeySourceException;
import com.nimbusds.jose.jwk.source.ImmutableSecret;
import com.nimbusds.jose.jwk.source.JWKSource;
import com.nimbusds.jose.jwk.source.JWKSourceBuilder;
import com.nimbusds.jose.proc.BadJOSEException;
import com.nimbusds.jose.proc.BadJWSException;
import com.nimbusds.jose.proc.JWSKeySelector;
import com.nimbusds.jose.proc.JWSVerificationKeySelector;
import com.nimbusds.jose.proc.SecurityContext;
import com.nimbusds.jose.util.DefaultResourceRetriever;
import com.nimbusds.jose.util.ResourceRetriever;
import com.nimbusds.jwt.JWT;
import com.nimbusds.jwt.JWTClaimNames;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.JWTParser;
import com.nimbusds.jwt.SignedJWT;
import com.nimbusds.jwt.proc.BadJWTException;
import com.nimbusds.jwt.proc.DefaultJWTClaimsVerifier;
import com.nimbusds.jwt.proc.DefaultJWTProcessor;
import java.net.MalformedURLException;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.text.ParseException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumSet;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Nimbus-based {@link TokenVerifier} (security-design 4). Exactly one mode per instance:
 * <ul>
 *   <li>HMAC: HS256 only, shared secret of at least 32 bytes (local development and tests);</li>
 *   <li>JWKS: RS256 and ES256 only, keys from an https JWKS endpoint, cached, refresh rate-limited.</li>
 * </ul>
 * Claims: {@code iss} exact, {@code aud} contains the audience, {@code exp} and {@code iat} required,
 * {@code nbf} honoured, 60 s clock skew, {@code sub} non-blank without surrounding whitespace, roles
 * read from a configurable claim name or JSON Pointer.
 *
 * <p>Instances are immutable after construction and safe for concurrent use. Nothing here logs;
 * {@link AuthenticationException} messages are fixed reasons that never contain the token, a secret
 * or claim values.
 */
public final class JwtTokenVerifier implements TokenVerifier {
    /** Tokens longer than this (characters; tokens are ASCII) are rejected without parsing (4.1). */
    static final int MAX_TOKEN_LENGTH = 16 * 1024;
    static final int MAX_CLOCK_SKEW_SECONDS = 60;
    static final int MIN_SECRET_BYTES = 32;
    static final int JWKS_CONNECT_TIMEOUT_MS = 2_000;
    static final int JWKS_READ_TIMEOUT_MS = 2_000;
    static final int JWKS_SIZE_LIMIT_BYTES = 50 * 1024;
    static final long JWKS_REFRESH_MIN_INTERVAL_MS = 30_000;
    static final String DEFAULT_ROLES_CLAIM = "roles";

    static final String ENV_ISSUER = "AUTH_ISSUER";
    static final String ENV_AUDIENCE = "AUTH_AUDIENCE";
    static final String ENV_JWKS_URL = "AUTH_JWKS_URL";
    static final String ENV_HMAC_SECRET = "AUTH_HMAC_SECRET";
    static final String ENV_ROLES_CLAIM = "AUTH_ROLES_CLAIM";

    private static final Set<JWSAlgorithm> JWKS_ALGORITHMS = Set.of(JWSAlgorithm.RS256, JWSAlgorithm.ES256);

    private final String mode;
    private final String issuer;
    private final DefaultJWTProcessor<SecurityContext> processor;
    /** Path from the claims object to the roles value: one element for a plain claim name. */
    private final List<String> rolesPath;

    private JwtTokenVerifier(String mode, JWSKeySelector<SecurityContext> keySelector,
                             String issuer, String audience, List<String> rolesPath) {
        this.mode = mode;
        this.issuer = issuer;
        this.rolesPath = List.copyOf(rolesPath);
        // Nimbus probes these sets with contains(null), which Set.of rejects: use null-tolerant sets.
        DefaultJWTClaimsVerifier<SecurityContext> claimsVerifier = new DefaultJWTClaimsVerifier<>(
                Collections.singleton(audience),
                new JWTClaimsSet.Builder().issuer(issuer).build(),
                new HashSet<>(List.of(JWTClaimNames.ISSUER, JWTClaimNames.AUDIENCE, JWTClaimNames.EXPIRATION_TIME,
                        JWTClaimNames.ISSUED_AT, JWTClaimNames.SUBJECT)),
                Collections.emptySet());
        claimsVerifier.setMaxClockSkew(MAX_CLOCK_SKEW_SECONDS);
        DefaultJWTProcessor<SecurityContext> p = new DefaultJWTProcessor<>();
        p.setJWSKeySelector(keySelector);
        p.setJWTClaimsSetVerifier(claimsVerifier);
        this.processor = p; // never mutated after this point
    }

    // ---------------------------------------------------------------- factories

    /** HMAC mode (HS256 only). {@code rolesClaim} null or blank means {@value #DEFAULT_ROLES_CLAIM}. */
    public static JwtTokenVerifier hmac(String secret, String issuer, String audience, String rolesClaim) {
        byte[] key = secretBytes(secret, "secret");
        return new JwtTokenVerifier("HMAC",
                new JWSVerificationKeySelector<>(JWSAlgorithm.HS256, new ImmutableSecret<>(key)),
                requireText(issuer, "issuer"), requireText(audience, "audience"),
                rolesPath(rolesClaim, "rolesClaim"));
    }

    /** JWKS mode (RS256, ES256 only); {@code jwksUrl} must be an absolute https URL. */
    public static JwtTokenVerifier jwks(String jwksUrl, String issuer, String audience, String rolesClaim) {
        URL url = httpsUrl(jwksUrl, "jwksUrl");
        String iss = requireText(issuer, "issuer");
        String aud = requireText(audience, "audience");
        List<String> path = rolesPath(rolesClaim, "rolesClaim");
        return withKeySource(remoteKeySource(url, jwksRetriever()), iss, aud, path);
    }

    /**
     * Builds the verifier from environment variables (security-design 4.5). A blank variable counts
     * as unset. Messages name variables and never contain values.
     *
     * @throws IllegalArgumentException on any invalid or missing setting
     */
    public static JwtTokenVerifier fromConfig(Map<String, String> env) {
        Objects.requireNonNull(env, "env");
        String issuer = value(env, ENV_ISSUER);
        if (issuer == null) {
            throw new IllegalArgumentException("Invalid configuration: " + ENV_ISSUER + " is required.");
        }
        String audience = value(env, ENV_AUDIENCE);
        if (audience == null) {
            throw new IllegalArgumentException("Invalid configuration: " + ENV_AUDIENCE + " is required.");
        }
        String jwksUrl = value(env, ENV_JWKS_URL);
        String secret = value(env, ENV_HMAC_SECRET);
        if ((jwksUrl == null) == (secret == null)) {
            throw new IllegalArgumentException("Invalid configuration: set exactly one of "
                    + ENV_JWKS_URL + " or " + ENV_HMAC_SECRET + ".");
        }
        List<String> path = rolesPath(value(env, ENV_ROLES_CLAIM), ENV_ROLES_CLAIM);
        if (secret != null) {
            byte[] key = secretBytes(secret, ENV_HMAC_SECRET);
            return new JwtTokenVerifier("HMAC",
                    new JWSVerificationKeySelector<>(JWSAlgorithm.HS256, new ImmutableSecret<>(key)),
                    issuer, audience, path);
        }
        URL url = httpsUrl(jwksUrl, ENV_JWKS_URL);
        return withKeySource(remoteKeySource(url, jwksRetriever()), issuer, audience, path);
    }

    /** Test-only entry: JWKS-mode verification (RS256, ES256) against any key source, e.g. in-memory. */
    static JwtTokenVerifier withKeySource(JWKSource<SecurityContext> keys, String issuer, String audience,
                                          String rolesClaim) {
        return withKeySource(Objects.requireNonNull(keys, "keys"), requireText(issuer, "issuer"),
                requireText(audience, "audience"), rolesPath(rolesClaim, "rolesClaim"));
    }

    private static JwtTokenVerifier withKeySource(JWKSource<SecurityContext> keys, String issuer,
                                                  String audience, List<String> rolesPath) {
        return new JwtTokenVerifier("JWKS", new JWSVerificationKeySelector<>(JWKS_ALGORITHMS, keys),
                issuer, audience, rolesPath);
    }

    /** HTTP retriever for the JWKS endpoint: 2 s connect, 2 s read, 50 KB size limit (4.2). */
    static DefaultResourceRetriever jwksRetriever() {
        return new DefaultResourceRetriever(JWKS_CONNECT_TIMEOUT_MS, JWKS_READ_TIMEOUT_MS, JWKS_SIZE_LIMIT_BYTES);
    }

    /**
     * Remote key source (4.2): cached (library default time-to-live), refresh on unknown {@code kid}
     * rate-limited with a 30 s window, one retry on fetch failure.
     */
    static JWKSource<SecurityContext> remoteKeySource(URL url, ResourceRetriever retriever) {
        return JWKSourceBuilder.<SecurityContext>create(url, retriever)
                .cache(true)
                .rateLimited(JWKS_REFRESH_MIN_INTERVAL_MS)
                .retrying(true)
                .build();
    }

    // ---------------------------------------------------------------- verification

    @Override
    public Principal verify(String token) throws AuthenticationException {
        if (token == null || token.isEmpty()) {
            throw new AuthenticationException("missing token");
        }
        if (token.length() > MAX_TOKEN_LENGTH) {
            throw new AuthenticationException("token too large");
        }
        JWTClaimsSet claims = verifiedClaims(token);
        String subject = claims.getSubject();
        if (subject == null || subject.isBlank() || !subject.equals(subject.strip())) {
            throw new AuthenticationException("invalid subject");
        }
        return new Principal(subject, rolesOf(claims));
    }

    private JWTClaimsSet verifiedClaims(String token) throws AuthenticationException {
        JWT jwt;
        try {
            jwt = JWTParser.parse(token);
        } catch (ParseException | RuntimeException e) {
            throw new AuthenticationException("malformed token");
        }
        if (!(jwt instanceof SignedJWT signed)) {
            throw new AuthenticationException("token is not signed"); // alg none (PlainJWT) or JWE
        }
        try {
            return processor.process(signed, null);
        } catch (BadJWSException e) {
            throw new AuthenticationException("invalid signature");
        } catch (BadJWTException e) {
            throw new AuthenticationException(claimFailure(e.getMessage()));
        } catch (BadJOSEException e) {
            throw new AuthenticationException("algorithm or key not accepted");
        } catch (KeySourceException e) {
            throw new AuthenticationException("signing keys unavailable");
        } catch (JOSEException | RuntimeException e) {
            throw new AuthenticationException("token could not be verified");
        }
    }

    /** Maps the claims verifier's message to a fixed reason; the message itself may hold claim values. */
    private static String claimFailure(String message) {
        String m = message == null ? "" : message;
        if (m.startsWith("Expired JWT")) {
            return "expired";
        }
        if (m.startsWith("JWT before use time")) {
            return "not yet valid";
        }
        if (m.startsWith("JWT audience rejected") || m.startsWith("JWT missing required audience")) {
            return "wrong audience";
        }
        if (m.startsWith("JWT iss claim")) {
            return "wrong issuer";
        }
        if (m.startsWith("JWT missing required claims")) {
            return "missing required claim";
        }
        return "claims rejected";
    }

    /**
     * Roles per security-design 4.3 and 4.4: absent, JSON null or an unresolvable pointer = no roles;
     * an array of strings = recognised names (unknown ignored); anything else = rejected.
     */
    private Set<Role> rolesOf(JWTClaimsSet claims) throws AuthenticationException {
        Object node = claims.getClaims();
        for (String step : rolesPath) {
            if (node instanceof Map<?, ?> object) {
                node = object.get(step);
            } else if (node instanceof List<?> array) {
                int index = arrayIndex(step, array.size());
                if (index < 0) {
                    return Set.of();
                }
                node = array.get(index);
            } else {
                return Set.of();
            }
            if (node == null) {
                return Set.of();
            }
        }
        if (!(node instanceof List<?> values)) {
            throw new AuthenticationException("roles claim is not an array");
        }
        Set<Role> roles = EnumSet.noneOf(Role.class);
        for (Object value : values) {
            if (!(value instanceof String name)) {
                throw new AuthenticationException("roles claim has a non-string element");
            }
            Role.parse(name).ifPresent(roles::add);
        }
        return roles;
    }

    /** RFC 6901 array index: "0" or digits without a leading zero, inside the array; else -1. */
    private static int arrayIndex(String step, int size) {
        if (!step.matches("0|[1-9][0-9]{0,8}")) {
            return -1;
        }
        int index = Integer.parseInt(step);
        return index < size ? index : -1;
    }

    // ---------------------------------------------------------------- validation helpers

    /**
     * A plain claim name selects one top-level claim; a value starting with "/" is a JSON Pointer
     * (RFC 6901). Null or blank means the default. Names with surrounding whitespace and pointers
     * with a bad "~" escape are rejected.
     */
    static List<String> rolesPath(String rolesClaim, String name) {
        if (rolesClaim == null || rolesClaim.isBlank()) {
            return List.of(DEFAULT_ROLES_CLAIM);
        }
        if (!rolesClaim.equals(rolesClaim.strip())) {
            throw invalid(name);
        }
        if (!rolesClaim.startsWith("/")) {
            return List.of(rolesClaim);
        }
        List<String> steps = new ArrayList<>();
        for (String raw : rolesClaim.substring(1).split("/", -1)) {
            for (int i = 0; i < raw.length(); i++) {
                if (raw.charAt(i) == '~'
                        && (i + 1 >= raw.length() || (raw.charAt(i + 1) != '0' && raw.charAt(i + 1) != '1'))) {
                    throw invalid(name);
                }
            }
            steps.add(raw.replace("~1", "/").replace("~0", "~"));
        }
        return Collections.unmodifiableList(steps);
    }

    private static byte[] secretBytes(String secret, String name) {
        if (secret == null) {
            throw new IllegalArgumentException("Invalid configuration: " + name + " is required.");
        }
        byte[] key = secret.getBytes(StandardCharsets.UTF_8);
        if (key.length < MIN_SECRET_BYTES) {
            throw new IllegalArgumentException("Invalid configuration: " + name + " must be at least "
                    + MIN_SECRET_BYTES + " bytes.");
        }
        return key;
    }

    private static URL httpsUrl(String value, String name) {
        if (value == null) {
            throw new IllegalArgumentException("Invalid configuration: " + name + " is required.");
        }
        try {
            URI uri = new URI(value);
            if (!uri.isAbsolute() || !"https".equalsIgnoreCase(uri.getScheme())
                    || uri.getHost() == null || uri.getHost().isEmpty()) {
                throw httpsRequired(name);
            }
            return uri.toURL();
        } catch (URISyntaxException | MalformedURLException | IllegalArgumentException e) {
            throw httpsRequired(name);
        }
    }

    private static IllegalArgumentException httpsRequired(String name) {
        return new IllegalArgumentException("Invalid configuration: " + name + " must be an absolute https:// URL.");
    }

    private static String requireText(String value, String name) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException("Invalid configuration: " + name + " is required.");
        }
        return value;
    }

    private static String value(Map<String, String> env, String name) {
        String v = env.get(name);
        return v == null || v.isBlank() ? null : v;
    }

    private static IllegalArgumentException invalid(String name) {
        return new IllegalArgumentException("Invalid configuration: " + name + " has an invalid value.");
    }

    /** Mode and issuer only; never the secret or the JWKS URL. */
    @Override
    public String toString() {
        return "JwtTokenVerifier[mode=" + mode + ", issuer=" + issuer + "]";
    }
}
