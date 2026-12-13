package com.assessment.waitlist.logging;

import java.io.FileDescriptor;
import java.io.FileOutputStream;
import java.io.OutputStream;
import java.io.UnsupportedEncodingException;
import java.nio.charset.StandardCharsets;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogManager;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import java.util.logging.StreamHandler;

/**
 * Logging setup: one JSON object per line on standard output. {@code System.Logger} (used by all production code)
 * runs on {@code java.util.logging} here, so replacing the root logger's handlers changes the output of every logger
 * in the application; the default level (INFO) is unchanged. Libraries that log through SLF4J (HikariCP) keep
 * their own backend and format.
 */
public final class JsonLogging {
    private JsonLogging() {
    }

    /** Replaces the root handlers with one that writes JSON lines to standard output. Call once, first thing in main. */
    public static void install() {
        install(new FileOutputStream(FileDescriptor.out)); // not System.out: unbuffered, one write per line
    }

    /** As {@link #install()}, writing to {@code out}. Returns the installed handler so a caller can remove it. */
    public static Handler install(OutputStream out) {
        Handler handler = new FlushingStreamHandler(out);
        Logger root = LogManager.getLogManager().getLogger("");
        for (Handler existing : root.getHandlers()) {
            root.removeHandler(existing);
        }
        root.addHandler(handler);
        return handler;
    }

    /** A {@link StreamHandler} that writes each record to its stream immediately. */
    private static final class FlushingStreamHandler extends StreamHandler {
        FlushingStreamHandler(OutputStream out) {
            super(out, new JsonLogFormatter());
            setLevel(Level.ALL);
            try {
                setEncoding(StandardCharsets.UTF_8.name());
            } catch (UnsupportedEncodingException e) {
                throw new IllegalStateException(e); // UTF-8 is always supported
            }
        }

        @Override
        public synchronized void publish(LogRecord record) {
            super.publish(record);
            flush();
        }
    }
}
