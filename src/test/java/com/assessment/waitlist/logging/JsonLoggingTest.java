package com.assessment.waitlist.logging;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.logging.Handler;
import java.util.logging.LogManager;
import java.util.logging.Logger;
import org.junit.jupiter.api.Test;

/** H2-05: the installed handler turns System.Logger calls into JSON lines on the given stream. */
class JsonLoggingTest {
    @Test
    void systemLoggerOutputBecomesOneJsonObjectPerLine() throws Exception {
        Logger root = LogManager.getLogManager().getLogger("");
        List<Handler> before = List.of(root.getHandlers());
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        Handler installed = JsonLogging.install(out);
        try {
            System.Logger log = System.getLogger("test.JsonLoggingTest");
            try (RequestContext ignored = RequestContext.open("rid-7")) {
                log.log(System.Logger.Level.INFO, "first \"quoted\"\nsecond line");
                log.log(System.Logger.Level.WARNING, "with field", LogFields.of("status", 503));
                log.log(System.Logger.Level.ERROR, "param {0}", "a\nb");
            }
            log.log(System.Logger.Level.DEBUG, "below the default level, not written");
            assertEquals(List.of(installed), List.of(root.getHandlers()), "the default console handler is replaced");
        } finally {
            for (Handler h : root.getHandlers()) {
                root.removeHandler(h);
            }
            before.forEach(root::addHandler);
            installed.close();
        }
        String text = out.toString(StandardCharsets.UTF_8);
        String[] lines = text.split("\n", -1);
        assertEquals(4, lines.length, text); // three lines and the empty remainder after the last line feed
        assertEquals("", lines[3]);
        JsonNode a = JsonLogFormatterTest.parseOneLine(lines[0] + "\n");
        JsonNode b = JsonLogFormatterTest.parseOneLine(lines[1] + "\n");
        JsonNode c = JsonLogFormatterTest.parseOneLine(lines[2] + "\n");
        assertEquals("first \"quoted\"\nsecond line", a.get("message").asText());
        assertEquals("INFO", a.get("level").asText());
        assertEquals("test.JsonLoggingTest", a.get("logger").asText());
        assertEquals("rid-7", a.get("requestId").asText());
        assertEquals("WARNING", b.get("level").asText());
        assertEquals(503, b.get("status").asInt());
        assertEquals("ERROR", c.get("level").asText());
        assertEquals("param a\nb", c.get("message").asText());
        assertTrue(text.endsWith("\n"));
    }
}
