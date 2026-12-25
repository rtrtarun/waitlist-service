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

    /** Runs {@code body} with a JSON handler on {@code out} installed, then restores the previous root handlers. */
    private static void withInstalled(java.io.OutputStream out, java.util.function.Consumer<Handler> body) {
        Logger root = LogManager.getLogManager().getLogger("");
        List<Handler> before = List.of(root.getHandlers());
        Handler installed = JsonLogging.install(out);
        try {
            body.accept(installed);
        } finally {
            for (Handler h : root.getHandlers()) {
                root.removeHandler(h);
            }
            before.forEach(root::addHandler);
        }
    }

    /** Writes a byte at a time and yields between bytes, so any missing mutual exclusion shows as mixed lines. */
    private static final class SlowOutputStream extends java.io.OutputStream {
        final ByteArrayOutputStream sink = new ByteArrayOutputStream();
        boolean closed;

        @Override
        public void write(int b) {
            sink.write(b);
            Thread.yield();
        }

        @Override
        public void write(byte[] b, int off, int len) {
            for (int i = off; i < off + len; i++) {
                write(b[i]); // still byte by byte, so an unguarded write would interleave
            }
        }

        @Override
        public void close() {
            closed = true;
        }
    }

    @Test
    void concurrentThreadsNeverInterleaveTheBytesOfALine() throws Exception {
        SlowOutputStream out = new SlowOutputStream();
        int threads = 8;
        int perThread = 40;
        withInstalled(out, handler -> {
            System.Logger log = System.getLogger("test.Concurrent");
            Thread[] pool = new Thread[threads];
            for (int t = 0; t < threads; t++) {
                String fill = String.valueOf((char) ('a' + t)).repeat(150);
                pool[t] = Thread.ofVirtual().start(() -> {
                    for (int i = 0; i < perThread; i++) {
                        log.log(System.Logger.Level.INFO, fill);
                    }
                });
            }
            try {
                for (Thread t : pool) {
                    t.join();
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });
        String[] lines = out.sink.toString(StandardCharsets.UTF_8).split("\n");
        assertEquals(threads * perThread, lines.length);
        for (String line : lines) {
            JsonNode n = JsonLogFormatterTest.parseOneLine(line + "\n");
            String message = n.get("message").asText();
            assertEquals(150, message.length());
            assertEquals(1, message.chars().distinct().count(), "bytes of two lines were mixed: " + message);
        }
    }

    @Test
    void closingTheHandlerFlushesButNeverClosesTheStream() {
        SlowOutputStream out = new SlowOutputStream();
        withInstalled(out, handler -> {
            handler.close();
            handler.close();
        });
        assertEquals(false, out.closed, "the handler writes to standard output and must not close it");
    }

    @Test
    void anSlf4jLogLineFromALibraryComesOutAsJsonWithClassNameOnlyExceptions() throws Exception {
        assertTrue(org.slf4j.LoggerFactory.getILoggerFactory().getClass().getName().contains("JDK14"),
                "SLF4J must be bound to java.util.logging (slf4j-jdk14), got "
                        + org.slf4j.LoggerFactory.getILoggerFactory().getClass().getName());
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        withInstalled(out, handler -> {
            org.slf4j.Logger hikari = org.slf4j.LoggerFactory.getLogger("com.zaxxer.hikari.pool.HikariPool");
            try (RequestContext ignored = RequestContext.open("rid-hikari")) {
                hikari.warn("HikariPool-1 - Failed to validate \"connection\"\n{}", "x",
                        new IllegalStateException("secret-in-message"));
            }
        });
        String text = out.toString(StandardCharsets.UTF_8);
        JsonNode n = JsonLogFormatterTest.parseOneLine(text);
        assertEquals("com.zaxxer.hikari.pool.HikariPool", n.get("logger").asText());
        assertEquals("WARNING", n.get("level").asText());
        assertEquals("HikariPool-1 - Failed to validate \"connection\"\nx", n.get("message").asText());
        assertEquals("rid-hikari", n.get("requestId").asText());
        assertEquals("java.lang.IllegalStateException", n.get("exception").asText());
        assertTrue(!text.contains("secret-in-message"));
    }
}
