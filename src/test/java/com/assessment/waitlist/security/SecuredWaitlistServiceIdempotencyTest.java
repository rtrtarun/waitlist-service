package com.assessment.waitlist.security;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.assessment.waitlist.api.CourseOfferingService;
import com.assessment.waitlist.model.DropResult;
import com.assessment.waitlist.model.DropStatus;
import com.assessment.waitlist.model.EnrollResult;
import com.assessment.waitlist.model.EnrollStatus;
import com.assessment.waitlist.model.IdempotentOutcome;
import com.assessment.waitlist.model.OfferingConfig;
import com.assessment.waitlist.model.StoredResponse;
import com.assessment.waitlist.service.InMemoryCourseOfferingService;
import com.assessment.waitlist.service.InMemoryLearnerDirectory;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import java.util.logging.SimpleFormatter;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** H2-07: the keyed enroll and drop of the secured service. */
class SecuredWaitlistServiceIdempotencyTest {
    private static final Principal LEARNER_A = new Principal("a", Set.of(Role.LEARNER));
    private static final Principal ADMIN = new Principal("x", Set.of(Role.ADMIN));
    private static final List<String> KEY = List.of("k1");

    private final Logger julLogger = Logger.getLogger(SecuredWaitlistService.class.getName());
    private final List<LogRecord> records = new CopyOnWriteArrayList<>();
    private final Handler capture = new Handler() {
        @Override
        public void publish(LogRecord record) {
            records.add(record);
        }

        @Override
        public void flush() {
        }

        @Override
        public void close() {
        }
    };
    private Level previousLevel;
    private boolean previousUseParent;

    private InMemoryCourseOfferingService domain;
    private SecuredWaitlistService secured;

    @BeforeEach
    void setUp() {
        previousLevel = julLogger.getLevel();
        previousUseParent = julLogger.getUseParentHandlers();
        julLogger.setLevel(Level.ALL);
        julLogger.setUseParentHandlers(false);
        julLogger.addHandler(capture);

        InMemoryLearnerDirectory directory = new InMemoryLearnerDirectory();
        for (String id : List.of("a", "b")) {
            directory.registerLearner(id, Set.of());
        }
        domain = new InMemoryCourseOfferingService(new OfferingConfig("CS201", 1, Set.of()), directory);
        secured = new SecuredWaitlistService(domain, directory);
    }

    @AfterEach
    void tearDown() {
        julLogger.removeHandler(capture);
        julLogger.setLevel(previousLevel);
        julLogger.setUseParentHandlers(previousUseParent);
    }

    private static StoredResponse encode(EnrollResult r) {
        return new StoredResponse(201, r.status().name());
    }

    private static StoredResponse encode(DropResult r) {
        return new StoredResponse(200, r.status().name());
    }

    private IdempotentOutcome<EnrollResult> enroll(Principal principal, List<String> keys, String requestHash) {
        return secured.enroll(principal, "a", keys, requestHash, SecuredWaitlistServiceIdempotencyTest::encode);
    }

    private IdempotentOutcome<DropResult> drop(Principal principal, List<String> keys, String requestHash) {
        return secured.drop(principal, "a", keys, requestHash, SecuredWaitlistServiceIdempotencyTest::encode);
    }

    private void assertOneLine(Level level, String expected) {
        assertEquals(1, records.size(), "exactly one decision line");
        assertEquals(level, records.get(0).getLevel());
        assertEquals(expected, new SimpleFormatter().formatMessage(records.get(0)));
        records.clear();
    }

    private static String line(String operation, String outcome) {
        return "access decision subject=\"a\" operation=" + operation + " target=\"a\" outcome=" + outcome;
    }

    @Test
    void keyedEnrollRunsOnceThenReplaysAndRefusesAnotherRequest() {
        var first = assertInstanceOf(IdempotentOutcome.Executed.class, enroll(LEARNER_A, KEY, "r1"));
        assertEquals(EnrollStatus.ENROLLED, ((EnrollResult) first.result()).status());
        assertOneLine(Level.INFO, line("ENROLL", "ENROLLED"));

        var again = assertInstanceOf(IdempotentOutcome.Replayed.class, enroll(LEARNER_A, KEY, "r1"));
        assertEquals(first.response(), again.response());
        assertOneLine(Level.INFO, line("ENROLL", "REPLAYED"));

        assertInstanceOf(IdempotentOutcome.KeyReused.class, enroll(LEARNER_A, KEY, "r2"));
        assertOneLine(Level.INFO, line("ENROLL", "KEY_REUSED"));
    }

    @Test
    void keyedDropRunsOnceThenReplaysAndRefusesAnotherRequest() {
        domain.enroll("a");

        var first = assertInstanceOf(IdempotentOutcome.Executed.class, drop(LEARNER_A, KEY, "r1"));
        assertEquals(DropStatus.DROPPED, ((DropResult) first.result()).status());
        assertOneLine(Level.INFO, line("DROP", "DROPPED"));

        var again = assertInstanceOf(IdempotentOutcome.Replayed.class, drop(LEARNER_A, KEY, "r1"));
        assertEquals(first.response(), again.response());
        assertOneLine(Level.INFO, line("DROP", "REPLAYED"));

        assertInstanceOf(IdempotentOutcome.KeyReused.class, drop(LEARNER_A, KEY, "r2"));
        assertOneLine(Level.INFO, line("DROP", "KEY_REUSED"));
    }

    @Test
    void theScopeIsTheCallersSubjectAndTheOperation() {
        assertInstanceOf(IdempotentOutcome.Executed.class, enroll(LEARNER_A, KEY, "r1"));

        assertInstanceOf(IdempotentOutcome.Executed.class, enroll(ADMIN, KEY, "r1"));
        assertInstanceOf(IdempotentOutcome.Executed.class, drop(LEARNER_A, KEY, "r1"));
        assertInstanceOf(IdempotentOutcome.Replayed.class, enroll(ADMIN, KEY, "r1"));
    }

    @Test
    void theShortestAndLongestVisibleAsciiKeysAreAccepted() {
        for (String key : List.of("!", "~", "k".repeat(255))) {
            assertInstanceOf(IdempotentOutcome.Executed.class, enroll(LEARNER_A, List.of(key), "r1"), key);
        }
    }

    @Test
    void aMissingRepeatedOrMalformedKeyRunsNothing() {
        List<List<String>> bad = new ArrayList<>(Arrays.asList(null, List.of(), List.of("k1", "k2"),
                Collections.singletonList(null)));
        for (String key : List.of("", " ", "a b", "a\n", "\u007F", "\u00E9", "k".repeat(256))) {
            bad.add(List.of(key));
        }
        for (List<String> keys : bad) {
            assertThrows(InvalidIdempotencyKeyException.class, () -> enroll(LEARNER_A, keys, "r1"));
            assertOneLine(Level.INFO, line("ENROLL", "INVALID_REQUEST"));
            assertThrows(InvalidIdempotencyKeyException.class, () -> drop(LEARNER_A, keys, "r1"));
            assertOneLine(Level.INFO, line("DROP", "INVALID_REQUEST"));
        }
        assertEquals(List.of(), domain.getSnapshot().enrolledIds());
    }

    @Test
    void thePermissionIsCheckedBeforeTheKey() {
        Principal other = new Principal("b", Set.of(Role.LEARNER));

        assertThrows(AccessDeniedException.class, () -> enroll(other, null, "r1"));
        assertThrows(AccessDeniedException.class, () -> drop(other, List.of(), "r1"));
        assertEquals(List.of(), domain.getSnapshot().enrolledIds());
    }

    @Test
    void anOfferingThatCannotStoreResponsesRunsNothing() {
        CourseOfferingService plain = (CourseOfferingService) Proxy.newProxyInstance(getClass().getClassLoader(),
                new Class<?>[] {CourseOfferingService.class}, (proxy, method, args) -> {
                    throw new AssertionError("no domain call expected: " + method.getName());
                });
        secured = new SecuredWaitlistService(plain, new InMemoryLearnerDirectory());

        assertThrows(IllegalStateException.class, () -> enroll(LEARNER_A, KEY, "r1"));
        assertOneLine(Level.WARNING, line("ENROLL", "ERROR"));
        assertThrows(IllegalStateException.class, () -> drop(LEARNER_A, KEY, "r1"));
        assertOneLine(Level.WARNING, line("DROP", "ERROR"));
    }
}
