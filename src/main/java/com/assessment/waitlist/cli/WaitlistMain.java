package com.assessment.waitlist.cli;

import com.assessment.waitlist.http.WaitlistApiApplication;
import com.assessment.waitlist.security.DevTokenCli;
import com.assessment.waitlist.security.Role;
import java.io.InputStreamReader;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.util.Arrays;
import java.util.Base64;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;

/**
 * The one entry point of the runnable jar: {@code java -jar course-waitlist.jar [command]}.
 *
 * <ul>
 *   <li>{@code serve} (the default when there is no command): the HTTP API, configured by environment variables
 *       exactly as before. The container image uses this mode.</li>
 *   <li>{@code dev}: the HTTP API on 127.0.0.1 with the in-memory store and a new development signing key, and
 *       ready-made tokens for an admin, a registrar and a learner. No database, no Docker, no set-up.</li>
 *   <li>{@code shell}: an interactive console for one offering, in memory, with no tokens.</li>
 *   <li>{@code demo}: the fixed demo scenario.</li>
 *   <li>{@code token}: mints one development token ({@link DevTokenCli}).</li>
 * </ul>
 *
 * <p>This class only chooses a mode. It contains no business logic.
 */
public final class WaitlistMain {
    static final String USAGE = String.join(System.lineSeparator(),
            "Usage: java -jar course-waitlist.jar [command] [options]",
            "",
            "Commands:",
            "  serve   Start the HTTP API, configured by environment variables (default).",
            "  dev     Start the HTTP API on this computer with sample tokens. Data is in memory only.",
            "  shell   Open an interactive console for one offering. Data is in memory only.",
            "          Options: --offering ID  --capacity N  --prereq COURSE[,COURSE]",
            "  demo    Run the fixed demo scenario.",
            "  token   Mint a development token: token <subject> <ROLE[,ROLE]> [ttlMinutes].",
            "  help    Show this text.");

    /** The issuer and audience of dev mode when the environment sets neither. */
    static final String DEV_ISSUER = "course-waitlist-dev";
    static final String DEV_AUDIENCE = "course-waitlist-api";
    /** Lifetime of the tokens that dev mode prints. */
    static final Duration DEV_TOKEN_TTL = Duration.ofHours(8);
    /** The learner id of the sample learner token. */
    static final String DEV_LEARNER = "alice";

    private WaitlistMain() {}

    public static void main(String[] args) throws Exception {
        String command = args.length == 0 ? "serve" : args[0];
        String[] rest = args.length == 0 ? args : Arrays.copyOfRange(args, 1, args.length);
        switch (command) {
            case "serve" -> WaitlistApiApplication.start(System.getenv());
            case "dev" -> WaitlistApiApplication.start(devEnvironment(System.getenv(), System.out, Clock.systemUTC()));
            case "shell" -> System.exit(WaitlistShell.run(rest,
                    new InputStreamReader(System.in, StandardCharsets.UTF_8), System.out, System.console() != null));
            case "demo" -> WaitlistDemoCli.main(rest);
            case "token" -> DevTokenCli.main(rest);
            case "help", "-h", "--help" -> System.out.println(USAGE);
            default -> {
                System.err.println("Unknown command: " + command);
                System.err.println(USAGE);
                System.exit(2);
            }
        }
    }

    /**
     * The environment of dev mode: the process environment with the PostgreSQL settings removed (dev mode always
     * keeps data in memory) and, when no token configuration is set, a new random HMAC key with a development issuer
     * and audience. Prints the sample tokens and the next steps to {@code out}. A key made here is never written
     * anywhere else, so the tokens stop working when the process stops.
     */
    static Map<String, String> devEnvironment(Map<String, String> processEnv, PrintStream out, Clock clock) {
        Map<String, String> env = new HashMap<>(processEnv);
        env.remove("DATABASE_URL");
        boolean ownKey = isBlank(env.get("AUTH_JWKS_URL")) && isBlank(env.get("AUTH_HMAC_SECRET"));
        if (ownKey) {
            env.put("AUTH_HMAC_SECRET", newSecret());
            env.putIfAbsent("AUTH_ISSUER", DEV_ISSUER);
            env.putIfAbsent("AUTH_AUDIENCE", DEV_AUDIENCE);
            env.remove("AUTH_ROLES_CLAIM");
        }
        String port = isBlank(env.get("PORT")) ? "8080" : env.get("PORT").strip();
        String base = "http://127.0.0.1:" + port + "/v1";
        out.println("Course Waitlist in dev mode. The data is in memory: it is lost when you stop the program.");
        if (!isBlank(env.get("AUTH_JWKS_URL"))) {
            out.println("AUTH_JWKS_URL is set: get tokens from your identity provider.");
        } else {
            String admin = DevTokenCli.mint(env, "admin", Set.of(Role.ADMIN), DEV_TOKEN_TTL, clock);
            String registrar = DevTokenCli.mint(env, "registrar", Set.of(Role.REGISTRAR), DEV_TOKEN_TTL, clock);
            String learner = DevTokenCli.mint(env, DEV_LEARNER, Set.of(Role.LEARNER), DEV_TOKEN_TTL, clock);
            out.println("Tokens for " + DEV_TOKEN_TTL.toHours() + " hours"
                    + (ownKey ? ", for this run only" : "") + ". Copy these lines into your terminal:");
            out.println("  export ADMIN_TOKEN=" + admin);
            out.println("  export REGISTRAR_TOKEN=" + registrar);
            out.println("  export LEARNER_TOKEN=" + learner + "   # learner id: " + DEV_LEARNER);
            out.println("Then, for example:");
            out.println("  curl -X PUT -H \"Authorization: Bearer $ADMIN_TOKEN\" \"" + base + "/learners/"
                    + DEV_LEARNER + "?completedCourses=CS101\"");
            out.println("  curl -X PUT -H \"Authorization: Bearer $LEARNER_TOKEN\" " + base + "/offering/enrollments/"
                    + DEV_LEARNER);
            out.println("  curl -H \"Authorization: Bearer $REGISTRAR_TOKEN\" " + base + "/offering");
        }
        out.println("API contract: " + base + "/openapi.yaml   Stop with Ctrl+C.");
        out.flush();
        return env;
    }

    private static final SecureRandom RANDOM = new SecureRandom();

    private static String newSecret() {
        byte[] bytes = new byte[48];
        RANDOM.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes); // 64 ASCII characters
    }

    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }
}
