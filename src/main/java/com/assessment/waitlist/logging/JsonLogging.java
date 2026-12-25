package com.assessment.waitlist.logging;

import java.io.FileDescriptor;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Objects;
import java.util.concurrent.locks.ReentrantLock;
import java.util.logging.ErrorManager;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogManager;
import java.util.logging.LogRecord;
import java.util.logging.Logger;

/**
 * Logging setup: one JSON object per line on standard output. {@code System.Logger} (used by all production code)
 * and SLF4J (HikariCP, through {@code slf4j-jdk14}) both run on {@code java.util.logging} here, so replacing the root
 * logger's handlers changes the output of every logger in the application; the default level (INFO) is unchanged,
 * except for Flyway, whose INFO lines quote the JDBC URL.
 */
public final class JsonLogging {
    /** Strong reference: {@code java.util.logging} holds named loggers weakly, so an unreferenced level would be lost. */
    private static final Logger HTTP_SERVER_LOGGER = Logger.getLogger("com.sun.net.httpserver");

    /** Flyway logs the JDBC URL at INFO and masks only some of its parameters, so only warnings and errors pass. */
    private static final Logger FLYWAY_LOGGER = Logger.getLogger("org.flywaydb");

    private JsonLogging() {
    }

    /** Replaces the root handlers with one that writes JSON lines to standard output. Call once, first thing in main. */
    public static void install() {
        install(new FileOutputStream(FileDescriptor.out)); // not System.out: raw bytes, one write per line
    }

    /** As {@link #install()}, writing to {@code out}. Returns the installed handler so a caller can remove it. */
    public static Handler install(OutputStream out) {
        Handler handler = new JsonStreamHandler(out);
        Logger root = LogManager.getLogManager().getLogger("");
        for (Handler existing : root.getHandlers()) {
            root.removeHandler(existing);
        }
        root.addHandler(handler);
        // The JDK server logs at FINE and below if an operator lowers the root level; keep it at INFO whatever happens.
        HTTP_SERVER_LOGGER.setLevel(Level.INFO);
        FLYWAY_LOGGER.setLevel(Level.WARNING);
        return handler;
    }

    /**
     * Writes each record as one {@code write} of one line's bytes under a {@link ReentrantLock}. A {@code Handler}
     * subclass with no {@code synchronized} method: a blocked stdout would otherwise pin the carrier thread of a
     * virtual thread (JDK 21). Formatting happens before the lock, so the lock covers only the write and flush.
     * {@link #close} flushes and never closes the stream, because it is the process's standard output.
     */
    private static final class JsonStreamHandler extends Handler {
        private final OutputStream out;
        private final JsonLogFormatter formatter = new JsonLogFormatter();
        private final ReentrantLock lock = new ReentrantLock();

        JsonStreamHandler(OutputStream out) {
            this.out = Objects.requireNonNull(out, "out must not be null");
            setLevel(Level.ALL);
        }

        @Override
        public void publish(LogRecord record) {
            if (record == null || !isLoggable(record)) {
                return;
            }
            byte[] line;
            try {
                line = formatter.format(record).getBytes(StandardCharsets.UTF_8);
            } catch (RuntimeException e) {
                reportError(null, e, ErrorManager.FORMAT_FAILURE);
                return;
            }
            lock.lock();
            try {
                out.write(line);
                out.flush();
            } catch (IOException e) {
                reportError(null, e, ErrorManager.WRITE_FAILURE);
            } finally {
                lock.unlock();
            }
        }

        @Override
        public void flush() {
            lock.lock();
            try {
                out.flush();
            } catch (IOException e) {
                reportError(null, e, ErrorManager.FLUSH_FAILURE);
            } finally {
                lock.unlock();
            }
        }

        @Override
        public void close() {
            flush(); // never close the stream: it is standard output
        }
    }
}
