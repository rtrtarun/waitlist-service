package com.assessment.waitlist.security;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.assessment.waitlist.api.CourseOfferingService;
import com.assessment.waitlist.api.LearnerRegistry;
import com.assessment.waitlist.model.CapacityResult;
import com.assessment.waitlist.model.CapacityStatus;
import com.assessment.waitlist.model.DropResult;
import com.assessment.waitlist.model.DropStatus;
import com.assessment.waitlist.model.EnrollResult;
import com.assessment.waitlist.model.EnrollStatus;
import com.assessment.waitlist.model.Learner;
import com.assessment.waitlist.model.OfferingConfig;
import com.assessment.waitlist.model.OfferingSnapshot;
import com.assessment.waitlist.model.OfferingSummary;
import com.assessment.waitlist.model.PromotionResult;
import com.assessment.waitlist.model.RegistrationState;
import com.assessment.waitlist.model.RegistrationStatus;
import com.assessment.waitlist.model.WaitlistPage;
import com.assessment.waitlist.model.WaitlistPageStatus;
import com.assessment.waitlist.service.InMemoryCourseOfferingService;
import com.assessment.waitlist.service.InMemoryLearnerDirectory;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import java.util.logging.SimpleFormatter;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;

class SecuredWaitlistServiceTest {
    private static final String PREREQ = "CS101";

    private static final Principal LEARNER_A = p("a", Role.LEARNER);
    private static final Principal REGISTRAR = p("r", Role.REGISTRAR);
    private static final Principal ADMIN = p("x", Role.ADMIN);
    private static final Principal NO_ROLES = p("a", new Role[0]);

    private InMemoryLearnerDirectory directory;
    private CountingOffering offering;
    private CountingRegistry registry;
    private SecuredWaitlistService secured;

    // Captures the System.Logger output (JUL backend). The field keeps the JUL logger strongly reachable.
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

    private static Principal p(String sub, Role... roles) {
        return new Principal(sub, Set.of(roles));
    }

    @BeforeEach
    void setUp() {
        previousLevel = julLogger.getLevel();
        previousUseParent = julLogger.getUseParentHandlers();
        capture.setLevel(Level.ALL);
        julLogger.setLevel(Level.ALL);
        julLogger.setUseParentHandlers(false);
        julLogger.addHandler(capture);

        directory = new InMemoryLearnerDirectory();
        for (String id : List.of("a", "b", "c", "r", "x")) {
            directory.registerLearner(id, Set.of(PREREQ));
        }
        CourseOfferingService domain =
                new InMemoryCourseOfferingService(new OfferingConfig("CS201", 1, Set.of(PREREQ)), directory);
        offering = new CountingOffering(domain);
        registry = new CountingRegistry(directory);
        secured = new SecuredWaitlistService(offering, registry);
    }

    @AfterEach
    void tearDown() {
        julLogger.removeHandler(capture);
        julLogger.setLevel(previousLevel);
        julLogger.setUseParentHandlers(previousUseParent);
    }

    // ---------------------------------------------------------------- state helpers

    /** Domain state visible through the existing interfaces: the offering snapshot and the learner records. */
    private record State(OfferingSnapshot snapshot, List<Optional<Learner>> learners) {
    }

    private State state() {
        List<Optional<Learner>> learners = new ArrayList<>();
        for (String id : List.of("a", "b", "c", "r", "x", "new")) {
            learners.add(directory.findLearner(id));
        }
        // Read through the raw domain, not the counting wrapper, so reading state is not a counted call.
        return new State(offering.delegate.getSnapshot(), learners);
    }

    /** Puts some learners in place so a denied call would have something to change. */
    private void seedEnrolledAndWaitlisted() {
        assertEquals(EnrollStatus.ENROLLED, secured.enroll(ADMIN, "b").status());
        assertEquals(EnrollStatus.WAITLISTED, secured.enroll(ADMIN, "a").status());
        offering.calls.set(0);
        registry.calls.set(0);
        records.clear();
    }

    private void assertDeniedAndUnchanged(Permission missing, Executable call) {
        State before = state();
        AccessDeniedException e = assertThrows(AccessDeniedException.class, call);
        assertEquals(missing, e.missingPermission());
        assertEquals(0, offering.calls.get(), "no offering call after a denial");
        assertEquals(0, registry.calls.get(), "no learner registry call after a denial");
        assertEquals(before, state(), "domain state unchanged by a denial");
        assertEquals(1, records.size(), "exactly one decision line");
        assertEquals(Level.INFO, records.get(0).getLevel(), "denials log at INFO");
        assertTrue(message(0).endsWith(" outcome=DENIED permission=" + missing.name()), message(0));
    }

    private String message(int i) {
        return new SimpleFormatter().formatMessage(records.get(i));
    }

    // ---------------------------------------------------------------- snapshot

    @Test
    void snapshotDeniedForLearnerAndNoRoles() {
        seedEnrolledAndWaitlisted();
        assertDeniedAndUnchanged(Permission.OFFERING_READ, () -> secured.snapshot(LEARNER_A));
        records.clear();
        assertDeniedAndUnchanged(Permission.OFFERING_READ, () -> secured.snapshot(NO_ROLES));
    }

    @Test
    void snapshotAllowedForRegistrarAndAdmin() {
        seedEnrolledAndWaitlisted();
        for (Principal staff : List.of(REGISTRAR, ADMIN)) {
            OfferingSnapshot s = secured.snapshot(staff);
            assertEquals(List.of("b"), s.enrolledIds());
            assertEquals(List.of("a"), s.waitlistIds());
        }
        assertEquals(2, offering.calls.get());
        assertEquals(2, records.size());
        assertEquals(Level.FINE, records.get(0).getLevel(), "successful reads log at DEBUG");
        assertEquals("access decision subject=\"r\" operation=SNAPSHOT target=- outcome=OK", message(0));
    }

    // ---------------------------------------------------------------- seat refill and capacity

    @Test
    void fillOpenSeatsDeniedForLearnerAndNoRoles() {
        seedEnrolledAndWaitlisted();
        assertDeniedAndUnchanged(Permission.ENROLLMENT_ANY, () -> secured.fillOpenSeats(LEARNER_A));
        records.clear();
        assertDeniedAndUnchanged(Permission.ENROLLMENT_ANY, () -> secured.fillOpenSeats(NO_ROLES));
    }

    @Test
    void fillOpenSeatsAllowedForRegistrarAndAdminWithOneDomainCallEach() {
        seedEnrolledAndWaitlisted();
        for (Principal staff : List.of(REGISTRAR, ADMIN)) {
            PromotionResult r = secured.fillOpenSeats(staff);
            assertEquals(List.of(), r.promotedLearnerIds()); // the one seat is taken
        }
        assertEquals(2, offering.calls.get(), "one domain call per secured call");
        assertEquals(Level.INFO, records.get(0).getLevel());
        assertEquals("access decision subject=\"r\" operation=FILL_SEATS target=- outcome=PROMOTED=0", message(0));
    }

    @Test
    void changeCapacityDeniedForEveryoneButAdmin() {
        seedEnrolledAndWaitlisted();
        for (Principal caller : List.of(LEARNER_A, REGISTRAR, NO_ROLES)) {
            records.clear();
            assertDeniedAndUnchanged(Permission.OFFERING_MANAGE, () -> secured.changeCapacity(caller, 5));
        }
    }

    @Test
    void adminChangesCapacityWithOneDomainCall() {
        seedEnrolledAndWaitlisted();
        CapacityResult r = secured.changeCapacity(ADMIN, 2);
        assertEquals(CapacityStatus.CHANGED, r.status());
        assertEquals(List.of("a"), r.promotedLearnerIds());
        assertEquals(1, offering.calls.get(), "one domain call per secured call");
        assertEquals("access decision subject=\"x\" operation=CHANGE_CAPACITY target=- outcome=CHANGED", message(0));
        assertEquals(CapacityStatus.INVALID_REQUEST, secured.changeCapacity(ADMIN, 0).status());
        assertTrue(message(1).endsWith("outcome=INVALID_REQUEST"), message(1));
    }

    // ---------------------------------------------------------------- own status (S1-10)

    @Test
    void learnerReadsOwnStatusAndStaffReadAny() {
        seedEnrolledAndWaitlisted();
        assertEquals(new RegistrationStatus("a", RegistrationState.WAITLISTED, Optional.of(1)),
                secured.status(LEARNER_A, "a"));
        assertEquals(Level.FINE, records.get(0).getLevel(), "successful reads log at DEBUG");
        assertEquals("access decision subject=\"a\" operation=STATUS target=\"a\" outcome=WAITLISTED", message(0));
        for (Principal staff : List.of(REGISTRAR, ADMIN)) {
            assertEquals(RegistrationState.ENROLLED, secured.status(staff, "b").state());
        }
    }

    @Test
    void statusOfSomeoneElseIsDeniedBeforeAnyDomainCall() {
        seedEnrolledAndWaitlisted();
        for (String target : new String[] {"b", "A", "a ", "ghost", "", null}) {
            records.clear();
            assertDeniedAndUnchanged(Permission.ENROLLMENT_ANY, () -> secured.status(LEARNER_A, target));
        }
        records.clear();
        assertDeniedAndUnchanged(Permission.ENROLLMENT_SELF, () -> secured.status(p("a"), "a"));
        assertThrows(NullPointerException.class, () -> secured.status(null, "a"));
    }

    // ---------------------------------------------------------------- waitlist page and summary (H2-01)

    @Test
    void waitlistPageAndSummaryDeniedForLearnerAndNoRoles() {
        seedEnrolledAndWaitlisted();
        for (Principal p : List.of(LEARNER_A, NO_ROLES)) {
            records.clear();
            assertDeniedAndUnchanged(Permission.OFFERING_READ, () -> secured.waitlistPage(p, 0, 50));
            records.clear();
            assertDeniedAndUnchanged(Permission.OFFERING_READ, () -> secured.summary(p));
        }
    }

    @Test
    void permissionIsCheckedBeforeThePagingArguments() {
        seedEnrolledAndWaitlisted();
        // A learner learns nothing about the arguments: denied before the domain sees them.
        for (long[] args : new long[][] {{-1, 50}, {0, 0}, {0, 101}, {Long.MIN_VALUE, Integer.MIN_VALUE}}) {
            records.clear();
            assertDeniedAndUnchanged(Permission.OFFERING_READ,
                    () -> secured.waitlistPage(LEARNER_A, args[0], (int) args[1]));
        }
        assertTrue(message(0).startsWith("access decision subject=\"a\" operation=WAITLIST_PAGE target=- "), message(0));
    }

    @Test
    void waitlistPageAndSummaryAllowedForRegistrarAndAdmin() {
        seedEnrolledAndWaitlisted();
        for (Principal staff : List.of(REGISTRAR, ADMIN, p("a", Role.LEARNER, Role.REGISTRAR))) {
            WaitlistPage page = secured.waitlistPage(staff, 0, 50);
            assertEquals(WaitlistPageStatus.OK, page.status());
            assertEquals(List.of("a"), page.learnerIds());
            assertTrue(page.nextAfter().isEmpty());
            assertEquals(new OfferingSummary("CS201", 1, 1, 1), secured.summary(staff));
        }
        assertEquals(6, offering.calls.get(), "one domain call per secured call");
        assertEquals(6, records.size(), "one decision line per call");
        for (LogRecord r : records) {
            assertEquals(Level.FINE, r.getLevel(), "successful reads log at DEBUG");
        }
        assertEquals("access decision subject=\"r\" operation=WAITLIST_PAGE target=- outcome=OK", message(0));
        assertEquals("access decision subject=\"r\" operation=SUMMARY target=- outcome=OK", message(1));
    }

    @Test
    void invalidPagingArgumentsReachTheDomainOnlyForStaffAndChangeNothing() {
        seedEnrolledAndWaitlisted();
        State before = state();
        WaitlistPage page = secured.waitlistPage(ADMIN, 0, 101);
        assertEquals(WaitlistPageStatus.INVALID_REQUEST, page.status());
        assertTrue(page.learnerIds().isEmpty());
        assertEquals(before, state());
        assertEquals(1, offering.calls.get());
        assertEquals(1, records.size());
        assertEquals(Level.FINE, records.get(0).getLevel());
        assertEquals("access decision subject=\"x\" operation=WAITLIST_PAGE target=- outcome=INVALID_REQUEST", message(0));
    }

    @Test
    void readsThroughTheSecuredServiceChangeNothing() {
        seedEnrolledAndWaitlisted();
        State before = state();
        secured.waitlistPage(REGISTRAR, 0, 1);
        secured.waitlistPage(ADMIN, Long.MAX_VALUE, 100);
        secured.summary(ADMIN);
        assertEquals(before, state());
    }

    // ---------------------------------------------------------------- enroll

    @Test
    void learnerEnrollsOwnId() {
        EnrollResult r = secured.enroll(LEARNER_A, "a");
        assertEquals(EnrollStatus.ENROLLED, r.status());
        assertEquals(List.of("a"), offering.delegate.getSnapshot().enrolledIds());
        assertEquals(1, records.size());
        assertEquals(Level.INFO, records.get(0).getLevel(), "mutations log at INFO");
        assertEquals("access decision subject=\"a\" operation=ENROLL target=\"a\" outcome=ENROLLED", message(0));
    }

    @Test
    void learnerCannotEnrollAnotherId() {
        seedEnrolledAndWaitlisted();
        assertDeniedAndUnchanged(Permission.ENROLLMENT_ANY, () -> secured.enroll(LEARNER_A, "c"));
    }

    @Test
    void noRolesCannotEnrollEvenOwnId() {
        assertDeniedAndUnchanged(Permission.ENROLLMENT_SELF, () -> secured.enroll(NO_ROLES, "a"));
        records.clear();
        assertDeniedAndUnchanged(Permission.ENROLLMENT_ANY, () -> secured.enroll(NO_ROLES, "c"));
    }

    @Test
    void registrarAndAdminEnrollAnyId() {
        assertEquals(EnrollStatus.ENROLLED, secured.enroll(REGISTRAR, "c").status());
        assertEquals(EnrollStatus.WAITLISTED, secured.enroll(ADMIN, "b").status());
        assertEquals(List.of("c"), offering.delegate.getSnapshot().enrolledIds());
        assertEquals(List.of("b"), offering.delegate.getSnapshot().waitlistIds());
    }

    @Test
    void learnerWhoIsAlsoRegistrarEnrollsAnotherId() {
        assertEquals(EnrollStatus.ENROLLED, secured.enroll(p("a", Role.LEARNER, Role.REGISTRAR), "c").status());
    }

    @Test
    void authorizedCallersGetTheUnchangedDomainOutcome() {
        assertEquals(EnrollStatus.LEARNER_NOT_FOUND, secured.enroll(ADMIN, "never-registered").status());
        assertEquals(EnrollStatus.INVALID_REQUEST, secured.enroll(ADMIN, " b ").status());
        assertEquals(EnrollStatus.INVALID_REQUEST, secured.enroll(ADMIN, "").status());
        assertEquals(EnrollStatus.INVALID_REQUEST, secured.enroll(ADMIN, null).status());
        assertEquals(DropStatus.NOT_ENROLLED, secured.drop(REGISTRAR, "never-registered").status());
        assertEquals(DropStatus.INVALID_REQUEST, secured.drop(REGISTRAR, null).status());
        assertEquals("access decision subject=\"x\" operation=ENROLL target=null outcome=INVALID_REQUEST", message(3));
    }

    // ---------------------------------------------------------------- drop

    @Test
    void learnerDropsOwnIdAndPromotionHappens() {
        secured.enroll(ADMIN, "a");
        secured.enroll(ADMIN, "b");
        DropResult r = secured.drop(LEARNER_A, "a");
        assertEquals(DropStatus.DROPPED, r.status());
        assertEquals(Optional.of("b"), r.promotedLearnerId());
        assertEquals("access decision subject=\"a\" operation=DROP target=\"a\" outcome=DROPPED", message(2));
    }

    @Test
    void learnerCannotDropAnotherId() {
        seedEnrolledAndWaitlisted();
        assertDeniedAndUnchanged(Permission.ENROLLMENT_ANY, () -> secured.drop(LEARNER_A, "b"));
    }

    @Test
    void noRolesCannotDropEvenOwnId() {
        seedEnrolledAndWaitlisted();
        assertDeniedAndUnchanged(Permission.ENROLLMENT_SELF, () -> secured.drop(NO_ROLES, "a"));
    }

    @Test
    void registrarAndAdminDropAnyId() {
        seedEnrolledAndWaitlisted();
        assertEquals(DropStatus.REMOVED_FROM_WAITLIST, secured.drop(REGISTRAR, "a").status());
        assertEquals(DropStatus.DROPPED, secured.drop(ADMIN, "b").status());
        assertEquals(List.of(), offering.delegate.getSnapshot().enrolledIds());
    }

    // ---------------------------------------------------------------- putLearner

    @Test
    void putLearnerDeniedForLearnerRegistrarAndNoRoles() {
        for (Principal p : List.of(LEARNER_A, REGISTRAR, NO_ROLES, p("a", Role.LEARNER, Role.REGISTRAR))) {
            records.clear();
            assertDeniedAndUnchanged(Permission.LEARNER_MANAGE, () -> secured.putLearner(p, "a", Set.of()));
            records.clear();
            assertDeniedAndUnchanged(Permission.LEARNER_MANAGE, () -> secured.putLearner(p, "new", Set.of(PREREQ)));
        }
    }

    @Test
    void putLearnerAllowedForAdmin() {
        Learner created = secured.putLearner(ADMIN, "new", Set.of(PREREQ));
        assertEquals(new Learner("new", Set.of(PREREQ)), created);
        assertEquals(Optional.of(created), directory.findLearner("new"));
        assertEquals(Level.INFO, records.get(0).getLevel());
        assertEquals("access decision subject=\"x\" operation=PUT_LEARNER target=\"new\" outcome=REGISTERED",
                message(0));
    }

    @Test
    void putLearnerInvalidInputKeepsTheRegistryException() {
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> secured.putLearner(ADMIN, " new ", Set.of()));
        assertEquals("learnerId must be non-blank with no leading/trailing whitespace and no control characters.", e.getMessage());
        assertThrows(IllegalArgumentException.class, () -> secured.putLearner(ADMIN, "new", null));
        assertEquals(Optional.empty(), directory.findLearner("new"));
        assertEquals(2, records.size(), "one decision line per call");
        assertEquals(Level.INFO, records.get(0).getLevel(), "invalid input logs at INFO");
        assertEquals(Level.INFO, records.get(1).getLevel());
        assertEquals("access decision subject=\"x\" operation=PUT_LEARNER target=\" new \" outcome=INVALID_REQUEST",
                message(0));
    }

    // ---------------------------------------------------------------- confusable, null and blank targets

    @Test
    void lookAlikeVariantsOfOwnIdAreSomeoneElse() {
        seedEnrolledAndWaitlisted();
        // Zero-width space after a; Cyrillic small a (U+0430); trailing newline; trailing NUL.
        List<String> variants = List.of(" a", "a ", "A", "a\u200B", "\u0430", "a\n", "a\u0000");
        for (String variant : variants) {
            records.clear();
            assertDeniedAndUnchanged(Permission.ENROLLMENT_ANY, () -> secured.enroll(LEARNER_A, variant));
            records.clear();
            assertDeniedAndUnchanged(Permission.ENROLLMENT_ANY, () -> secured.drop(LEARNER_A, variant));
        }
    }

    @Test
    void nullAndBlankTargetsAreDeniedToLearners() {
        seedEnrolledAndWaitlisted();
        for (String target : new String[] {null, "", " ", "\t"}) {
            records.clear();
            assertDeniedAndUnchanged(Permission.ENROLLMENT_ANY, () -> secured.enroll(LEARNER_A, target));
            records.clear();
            assertDeniedAndUnchanged(Permission.ENROLLMENT_ANY, () -> secured.drop(LEARNER_A, target));
        }
        records.clear();
        assertThrows(AccessDeniedException.class, () -> secured.enroll(LEARNER_A, null));
        assertEquals("access decision subject=\"a\" operation=ENROLL target=null outcome=DENIED permission=ENROLLMENT_ANY",
                message(0));
    }

    @Test
    void nullPrincipalIsRejectedBeforeAnyDomainCall() {
        State before = state();
        assertThrows(NullPointerException.class, () -> secured.snapshot(null));
        assertThrows(NullPointerException.class, () -> secured.waitlistPage(null, 0, 50));
        assertThrows(NullPointerException.class, () -> secured.summary(null));
        assertThrows(NullPointerException.class, () -> secured.enroll(null, "a"));
        assertThrows(NullPointerException.class, () -> secured.drop(null, "a"));
        assertThrows(NullPointerException.class, () -> secured.putLearner(null, "a", Set.of()));
        assertEquals(0, offering.calls.get());
        assertEquals(0, registry.calls.get());
        assertEquals(before, state());
    }

    // ---------------------------------------------------------------- logging

    @Test
    void denialForTargetWithNewlineProducesExactlyOneLogLine() {
        assertThrows(AccessDeniedException.class, () -> secured.enroll(LEARNER_A, "a\nb"));
        assertEquals(1, records.size());
        String line = message(0);
        assertFalse(line.contains("\n") || line.contains("\r"), line);
        assertEquals("access decision subject=\"a\" operation=ENROLL target=\"a\\nb\" outcome=DENIED"
                + " permission=ENROLLMENT_ANY", line);
    }

    @Test
    void callerControlledValuesCannotForgeFieldsOrLines() {
        Principal oddSubject = p("s\r\nINFO forged", Role.LEARNER);
        assertThrows(AccessDeniedException.class,
                () -> secured.drop(oddSubject, "b\" outcome=DROPPED\nINFO access decision"));
        assertEquals(1, records.size());
        assertEquals("access decision subject=\"s\\r\\nINFO forged\" operation=DROP"
                + " target=\"b\\\" outcome=DROPPED\\nINFO access decision\" outcome=DENIED permission=ENROLLMENT_ANY",
                message(0));
    }

    @Test
    void overLongTargetIsTruncatedInTheLog() {
        assertThrows(AccessDeniedException.class, () -> secured.enroll(LEARNER_A, "z".repeat(10_000)));
        assertTrue(message(0).contains("target=\"" + "z".repeat(128) + LogSanitizer.TRUNCATION_MARKER + "\""));
    }

    /** Asserts the last call wrote exactly one ERROR line at WARNING without the throwable's message. */
    private void assertOneErrorLine(String expected) {
        assertEquals(1, records.size(), "exactly one decision line");
        assertEquals(Level.WARNING, records.get(0).getLevel(), "failures log at WARNING whatever the operation");
        assertEquals(expected, message(0));
        assertFalse(message(0).contains("store down"));
        records.clear();
    }

    @Test
    void runtimeFailureOnEveryOperationIsLoggedOnceWithoutItsMessageAndRethrown() {
        IllegalStateException boom = new IllegalStateException("store down for id a\nb");
        SecuredWaitlistService s = new SecuredWaitlistService(new FailingOffering(boom), new FailingRegistry(boom));
        assertSame(boom, assertThrows(IllegalStateException.class, () -> s.enroll(ADMIN, "a\nb")));
        assertOneErrorLine("access decision subject=\"x\" operation=ENROLL target=\"a\\nb\" outcome=ERROR");
        assertSame(boom, assertThrows(IllegalStateException.class, () -> s.drop(LEARNER_A, "a")));
        assertOneErrorLine("access decision subject=\"a\" operation=DROP target=\"a\" outcome=ERROR");
        assertSame(boom, assertThrows(IllegalStateException.class, () -> s.snapshot(REGISTRAR)));
        assertOneErrorLine("access decision subject=\"r\" operation=SNAPSHOT target=- outcome=ERROR");
        assertSame(boom, assertThrows(IllegalStateException.class, () -> s.waitlistPage(REGISTRAR, 0, 50)));
        assertOneErrorLine("access decision subject=\"r\" operation=WAITLIST_PAGE target=- outcome=ERROR");
        assertSame(boom, assertThrows(IllegalStateException.class, () -> s.summary(ADMIN)));
        assertOneErrorLine("access decision subject=\"x\" operation=SUMMARY target=- outcome=ERROR");
        assertSame(boom, assertThrows(IllegalStateException.class, () -> s.putLearner(ADMIN, "n", Set.of())));
        assertOneErrorLine("access decision subject=\"x\" operation=PUT_LEARNER target=\"n\" outcome=ERROR");
        assertSame(boom, assertThrows(IllegalStateException.class, () -> s.status(LEARNER_A, "a")));
        assertOneErrorLine("access decision subject=\"a\" operation=STATUS target=\"a\" outcome=ERROR");
    }

    @Test
    void errorFromTheDelegateIsLoggedOnceAndRethrownUnchanged() {
        Error boom = new Error("store down");
        SecuredWaitlistService s = new SecuredWaitlistService(new FailingOffering(boom), new FailingRegistry(boom));
        assertSame(boom, assertThrows(Error.class, () -> s.enroll(LEARNER_A, "a")));
        assertOneErrorLine("access decision subject=\"a\" operation=ENROLL target=\"a\" outcome=ERROR");
        assertSame(boom, assertThrows(Error.class, () -> s.drop(REGISTRAR, "b")));
        assertOneErrorLine("access decision subject=\"r\" operation=DROP target=\"b\" outcome=ERROR");
        assertSame(boom, assertThrows(Error.class, () -> s.snapshot(ADMIN)));
        assertOneErrorLine("access decision subject=\"x\" operation=SNAPSHOT target=- outcome=ERROR");
        assertSame(boom, assertThrows(Error.class, () -> s.putLearner(ADMIN, "n", Set.of())));
        assertOneErrorLine("access decision subject=\"x\" operation=PUT_LEARNER target=\"n\" outcome=ERROR");
    }

    @Test
    void undeclaredCheckedExceptionIsLoggedOnceAndRethrownUnchanged() {
        IOException boom = new IOException("store down");
        SecuredWaitlistService s = new SecuredWaitlistService(new FailingOffering(boom), registry);
        assertSame(boom, assertThrows(IOException.class, () -> s.drop(ADMIN, "a")));
        assertOneErrorLine("access decision subject=\"x\" operation=DROP target=\"a\" outcome=ERROR");
    }

    @Test
    void nullDomainResultStillWritesOneLine() {
        SecuredWaitlistService s = new SecuredWaitlistService(new FailingOffering(null), registry);
        assertThrows(NullPointerException.class, () -> s.drop(ADMIN, "a"));
        assertOneErrorLine("access decision subject=\"x\" operation=DROP target=\"a\" outcome=ERROR");
    }

    @Test
    void accessDeniedExceptionCarriesOnlyThePermission() {
        AccessDeniedException e = assertThrows(AccessDeniedException.class,
                () -> secured.enroll(LEARNER_A, "secret-target"));
        assertEquals(Permission.ENROLLMENT_ANY, e.missingPermission());
        assertEquals("Missing permission: ENROLLMENT_ANY", e.getMessage());
        assertThrows(NullPointerException.class, () -> new AccessDeniedException(null));
    }

    @Test
    void constructorRejectsNullDelegates() {
        assertThrows(NullPointerException.class, () -> new SecuredWaitlistService(null, registry));
        assertThrows(NullPointerException.class, () -> new SecuredWaitlistService(offering, null));
    }

    // ---------------------------------------------------------------- failing delegates

    /** Throws any Throwable, including a checked one, without declaring it (as a misbehaving delegate could). */
    @SuppressWarnings("unchecked")
    private static <E extends Throwable> RuntimeException sneakyThrow(Throwable t) throws E {
        throw (E) t;
    }

    /** Throws the given throwable from every method; with null, returns null results instead. */
    private static final class FailingOffering implements CourseOfferingService {
        private final Throwable failure;

        FailingOffering(Throwable failure) {
            this.failure = failure;
        }

        private <T> T fail() {
            if (failure == null) {
                return null;
            }
            throw SecuredWaitlistServiceTest.<RuntimeException>sneakyThrow(failure);
        }

        @Override
        public EnrollResult enroll(String learnerId) {
            return fail();
        }

        @Override
        public DropResult drop(String learnerId) {
            return fail();
        }

        @Override
        public OfferingSnapshot getSnapshot() {
            return fail();
        }

        @Override
        public WaitlistPage getWaitlistPage(long after, int limit) {
            return fail();
        }

        @Override
        public OfferingSummary getSummary() {
            return fail();
        }

        @Override
        public RegistrationStatus statusOf(String learnerId) {
            return fail();
        }

        @Override
        public PromotionResult fillOpenSeats() {
            return fail();
        }

        @Override
        public CapacityResult changeCapacity(int newCapacity) {
            return fail();
        }
    }

    /** Throws the given throwable from registerLearner; the other methods are not used by the secured service. */
    private static final class FailingRegistry implements LearnerRegistry {
        private final Throwable failure;

        FailingRegistry(Throwable failure) {
            this.failure = failure;
        }

        @Override
        public Learner registerLearner(String learnerId, Set<String> completedCourses) {
            throw SecuredWaitlistServiceTest.<RuntimeException>sneakyThrow(failure);
        }

        @Override
        public Learner updateCompletedCourses(String learnerId, Set<String> completedCourses) {
            throw new UnsupportedOperationException();
        }

        @Override
        public boolean removeLearner(String learnerId) {
            throw new UnsupportedOperationException();
        }

        @Override
        public Optional<Learner> findLearner(String learnerId) {
            throw new UnsupportedOperationException();
        }
    }

    // ---------------------------------------------------------------- counting decorators over the in-memory store

    private static final class CountingOffering implements CourseOfferingService {
        final CourseOfferingService delegate;
        final AtomicInteger calls = new AtomicInteger();

        CountingOffering(CourseOfferingService delegate) {
            this.delegate = delegate;
        }

        @Override
        public EnrollResult enroll(String learnerId) {
            calls.incrementAndGet();
            return delegate.enroll(learnerId);
        }

        @Override
        public DropResult drop(String learnerId) {
            calls.incrementAndGet();
            return delegate.drop(learnerId);
        }

        @Override
        public OfferingSnapshot getSnapshot() {
            calls.incrementAndGet();
            return delegate.getSnapshot();
        }

        @Override
        public WaitlistPage getWaitlistPage(long after, int limit) {
            calls.incrementAndGet();
            return delegate.getWaitlistPage(after, limit);
        }

        @Override
        public OfferingSummary getSummary() {
            calls.incrementAndGet();
            return delegate.getSummary();
        }

        @Override
        public RegistrationStatus statusOf(String learnerId) {
            calls.incrementAndGet();
            return delegate.statusOf(learnerId);
        }

        @Override
        public PromotionResult fillOpenSeats() {
            calls.incrementAndGet();
            return delegate.fillOpenSeats();
        }

        @Override
        public CapacityResult changeCapacity(int newCapacity) {
            calls.incrementAndGet();
            return delegate.changeCapacity(newCapacity);
        }
    }

    private static final class CountingRegistry implements LearnerRegistry {
        final LearnerRegistry delegate;
        final AtomicInteger calls = new AtomicInteger();

        CountingRegistry(LearnerRegistry delegate) {
            this.delegate = delegate;
        }

        @Override
        public Learner registerLearner(String learnerId, Set<String> completedCourses) {
            calls.incrementAndGet();
            return delegate.registerLearner(learnerId, completedCourses);
        }

        @Override
        public Learner updateCompletedCourses(String learnerId, Set<String> completedCourses) {
            calls.incrementAndGet();
            return delegate.updateCompletedCourses(learnerId, completedCourses);
        }

        @Override
        public boolean removeLearner(String learnerId) {
            calls.incrementAndGet();
            return delegate.removeLearner(learnerId);
        }

        @Override
        public Optional<Learner> findLearner(String learnerId) {
            calls.incrementAndGet();
            return delegate.findLearner(learnerId);
        }
    }
}
