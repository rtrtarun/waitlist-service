package com.assessment.waitlist.security;

import com.nimbusds.jose.JOSEException;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.MACSigner;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Date;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Development token tool (security-design 4.6): mints an HS256 JWT that {@link JwtTokenVerifier}
 * accepts in HMAC mode, from the same {@code AUTH_*} configuration the service reads.
 *
 * <p>Usage: {@code DevTokenCli <subject> <ROLE[,ROLE]> [ttlMinutes=60]}. The token is the only thing
 * written to standard output, so {@code TOKEN=$(...)} works. Everything else (usage, errors) goes to
 * standard error. Exit code 0 on success, 2 for a usage error, 1 for a configuration error.
 *
 * <p>Reads {@code AUTH_ISSUER}, {@code AUTH_AUDIENCE}, {@code AUTH_HMAC_SECRET} and, when set,
 * {@code AUTH_ROLES_CLAIM} (a plain claim name or a JSON Pointer, so the token carries its roles where
 * the verifier looks for them). The whole configuration is validated with
 * {@link JwtTokenVerifier#fromConfig}, so a production-style configuration (JWKS) or a secret that
 * is too short is refused; the minted token is verified once before it is printed. The header carries
 * {@code alg} only: the verifier rejects an HS256 token with a {@code kid} in HMAC mode.
 *
 * <p>Messages name variables and never contain the secret or the token (except the token itself on
 * standard output). Tokens expire after at most {@value #MAX_TTL_MINUTES} minutes.
 */
public final class DevTokenCli {
    static final int DEFAULT_TTL_MINUTES = 60;
    static final int MAX_TTL_MINUTES = 24 * 60;
    static final String USAGE = "Usage: DevTokenCli <subject> <ROLE[,ROLE]> [ttlMinutes=" + DEFAULT_TTL_MINUTES
            + "]   (roles: LEARNER, REGISTRAR, ADMIN; ttl 1.." + MAX_TTL_MINUTES + " minutes)";

    private DevTokenCli() {}

    public static void main(String[] args) {
        System.exit(run(args, System.getenv(), Clock.systemUTC(), System.out, System.err));
    }

    /**
     * Runs the tool; the token goes to {@code out}, diagnostics to {@code err}.
     *
     * @return the process exit code: 0, 1 (configuration or signing failure) or 2 (usage error)
     */
    public static int run(String[] args, Map<String, String> env, Clock clock, PrintStream out, PrintStream err) {
        if (args.length < 2 || args.length > 3) {
            err.println(USAGE);
            return 2;
        }
        try {
            String subject = subject(args[0]);
            Set<Role> roles = roles(args[1]);
            int ttl = args.length == 3 ? ttlMinutes(args[2]) : DEFAULT_TTL_MINUTES;
            out.println(mint(env, subject, roles, Duration.ofMinutes(ttl), clock));
            return 0;
        } catch (UsageException e) {
            err.println(e.getMessage());
            err.println(USAGE);
            return 2;
        } catch (IllegalArgumentException e) {
            err.println(e.getMessage());
            return 1;
        }
    }

    /**
     * Mints a signed token for {@code subject} with {@code roles}, valid from now for {@code ttl}.
     *
     * <p>{@code clock} must be near real time: the self-check at the end verifies the token with the
     * verifier, which judges {@code exp} and {@code iat} against the wall clock (with 60 s skew), so a
     * token minted with a clock far in the past or future is refused here.
     *
     * @throws IllegalArgumentException if {@code ttl} is outside 1 minute to {@value #MAX_TTL_MINUTES} minutes,
     *         or the configuration is missing or invalid (message names variables only)
     */
    public static String mint(Map<String, String> env, String subject, Set<Role> roles, Duration ttl, Clock clock) {
        if (ttl == null || ttl.compareTo(Duration.ofMinutes(1)) < 0
                || ttl.compareTo(Duration.ofMinutes(MAX_TTL_MINUTES)) > 0) {
            throw new IllegalArgumentException("Invalid ttl: use a lifetime from 1 to " + MAX_TTL_MINUTES + " minutes.");
        }
        String secret = env.get(JwtTokenVerifier.ENV_HMAC_SECRET);
        if (secret == null || secret.isBlank()) {
            throw new IllegalArgumentException("Invalid configuration: " + JwtTokenVerifier.ENV_HMAC_SECRET
                    + " is required to mint development tokens.");
        }
        JwtTokenVerifier verifier = JwtTokenVerifier.fromConfig(env); // validates every AUTH_* value
        String issuer = env.get(JwtTokenVerifier.ENV_ISSUER);
        String audience = env.get(JwtTokenVerifier.ENV_AUDIENCE);
        List<String> rolesPath = JwtTokenVerifier.rolesPath(env.get(JwtTokenVerifier.ENV_ROLES_CLAIM),
                JwtTokenVerifier.ENV_ROLES_CLAIM);

        Instant now = clock.instant();
        List<String> roleNames = new ArrayList<>();
        for (Role role : roles) {
            roleNames.add(role.name());
        }
        JWTClaimsSet.Builder claims = new JWTClaimsSet.Builder()
                .issuer(issuer)
                .audience(audience)
                .subject(subject)
                .issueTime(Date.from(now))
                .expirationTime(Date.from(now.plus(ttl)));
        claims.claim(rolesPath.get(0), nested(rolesPath.subList(1, rolesPath.size()), roleNames));

        String token;
        try {
            SignedJWT jwt = new SignedJWT(new JWSHeader(JWSAlgorithm.HS256), claims.build());
            jwt.sign(new MACSigner(secret.getBytes(StandardCharsets.UTF_8)));
            token = jwt.serialize();
        } catch (JOSEException e) {
            throw new IllegalArgumentException("Could not sign the token.");
        }
        try {
            verifier.verify(token); // self-check: the service would accept what we print
        } catch (AuthenticationException e) {
            throw new IllegalArgumentException("The minted token was not accepted by the verifier configuration ("
                    + e.getMessage() + ").");
        }
        return token;
    }

    /** Wraps {@code value} in one JSON object per remaining pointer step. */
    private static Object nested(List<String> steps, Object value) {
        Object node = value;
        for (int i = steps.size() - 1; i >= 0; i--) {
            Map<String, Object> object = new HashMap<>();
            object.put(steps.get(i), node);
            node = object;
        }
        return node;
    }

    private static String subject(String arg) {
        // the verifier's own rule (Java whitespace or a Unicode space such as NBSP at either end), so a
        // subject it would refuse is a usage error here rather than a failed self-check
        if (arg.isBlank() || JwtTokenVerifier.isPadding(arg.charAt(0))
                || JwtTokenVerifier.isPadding(arg.charAt(arg.length() - 1))) {
            throw new UsageException("Invalid subject: it must be non-blank without surrounding whitespace.");
        }
        return arg;
    }

    private static Set<Role> roles(String arg) {
        Set<Role> roles = EnumSet.noneOf(Role.class);
        for (String name : arg.split(",", -1)) {
            roles.add(Role.parse(name).orElseThrow(() -> new UsageException(
                    "Invalid role list: use a comma-separated list of LEARNER, REGISTRAR, ADMIN.")));
        }
        return roles;
    }

    private static int ttlMinutes(String arg) {
        try {
            int minutes = Integer.parseInt(arg);
            if (minutes >= 1 && minutes <= MAX_TTL_MINUTES) {
                return minutes;
            }
        } catch (NumberFormatException e) {
            // falls through to the message below
        }
        throw new UsageException("Invalid ttlMinutes: use a whole number from 1 to " + MAX_TTL_MINUTES + ".");
    }

    /** Bad command-line arguments (exit code 2). */
    private static final class UsageException extends IllegalArgumentException {
        private static final long serialVersionUID = 1L;

        UsageException(String message) {
            super(message);
        }
    }
}
