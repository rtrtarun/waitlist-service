package com.assessment.waitlist.cli;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.assessment.waitlist.security.JwtTokenVerifier;
import com.assessment.waitlist.security.Principal;
import com.assessment.waitlist.security.Role;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;

class WaitlistMainTest {
    private static final Pattern EXPORT = Pattern.compile("export (\\w+)=(\\S+)");

    private static String capture(Map<String, String> processEnv, Map<String, String>[] result) {
        ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        result[0] = WaitlistMain.devEnvironment(processEnv,
                new PrintStream(buffer, true, StandardCharsets.UTF_8), Clock.systemUTC());
        return buffer.toString(StandardCharsets.UTF_8);
    }

    @Test
    @SuppressWarnings("unchecked")
    void devModeMakesItsOwnKeyAndPrintsTokensThatTheServiceAccepts() throws Exception {
        Map<String, String>[] env = new Map[1];
        String out = capture(Map.of("DATABASE_URL", "jdbc:postgresql://db/x", "PORT", "9090"), env);

        assertFalse(env[0].containsKey("DATABASE_URL"), "dev mode always keeps data in memory");
        assertEquals(WaitlistMain.DEV_ISSUER, env[0].get("AUTH_ISSUER"));
        assertEquals(WaitlistMain.DEV_AUDIENCE, env[0].get("AUTH_AUDIENCE"));
        assertEquals(64, env[0].get("AUTH_HMAC_SECRET").length());
        assertFalse(out.contains(env[0].get("AUTH_HMAC_SECRET")), "the key is never printed");
        assertTrue(out.contains("http://127.0.0.1:9090/v1/openapi.yaml"), out);

        JwtTokenVerifier verifier = JwtTokenVerifier.fromConfig(env[0]);
        Matcher m = EXPORT.matcher(out);
        int tokens = 0;
        while (m.find()) {
            Principal p = verifier.verify(m.group(2));
            switch (m.group(1)) {
                case "ADMIN_TOKEN" -> assertEquals(Set.of(Role.ADMIN), p.roles());
                case "REGISTRAR_TOKEN" -> assertEquals(Set.of(Role.REGISTRAR), p.roles());
                case "LEARNER_TOKEN" -> {
                    assertEquals(Set.of(Role.LEARNER), p.roles());
                    assertEquals(WaitlistMain.DEV_LEARNER, p.subject());
                }
                default -> throw new AssertionError(m.group(1));
            }
            tokens++;
        }
        assertEquals(3, tokens, out);
    }

    @Test
    @SuppressWarnings("unchecked")
    void everyDevRunHasANewKey() {
        Map<String, String>[] first = new Map[1];
        Map<String, String>[] second = new Map[1];
        capture(Map.of(), first);
        capture(Map.of(), second);
        assertNotEquals(first[0].get("AUTH_HMAC_SECRET"), second[0].get("AUTH_HMAC_SECRET"));
    }

    @Test
    @SuppressWarnings("unchecked")
    void devModeKeepsATokenConfigurationThatIsAlreadySet() {
        Map<String, String>[] env = new Map[1];
        String out = capture(Map.of("AUTH_JWKS_URL", "https://idp.example/jwks", "AUTH_ISSUER", "https://idp.example",
                "AUTH_AUDIENCE", "waitlist"), env);
        assertEquals("https://idp.example/jwks", env[0].get("AUTH_JWKS_URL"));
        assertFalse(env[0].containsKey("AUTH_HMAC_SECRET"));
        assertTrue(out.contains("get tokens from your identity provider"), out);
        assertFalse(out.contains("export "), out);
    }

    @Test
    void helpPrintsTheCommands() throws Exception {
        PrintStream original = System.out;
        ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        System.setOut(new PrintStream(buffer, true, StandardCharsets.UTF_8));
        try {
            WaitlistMain.main(new String[] {"help"});
        } finally {
            System.setOut(original);
        }
        String out = buffer.toString(StandardCharsets.UTF_8);
        for (String command : new String[] {"serve", "dev", "shell", "demo", "token"}) {
            assertTrue(out.contains("  " + command + " "), out);
        }
    }
}
