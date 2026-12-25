package com.assessment.waitlist.security;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.assessment.waitlist.api.CourseOfferingService;
import com.assessment.waitlist.api.LearnerRegistry;
import com.assessment.waitlist.model.OfferingConfig;
import com.assessment.waitlist.observability.TestTelemetry;
import com.assessment.waitlist.observability.Telemetry;
import com.assessment.waitlist.service.InMemoryCourseOfferingService;
import com.assessment.waitlist.service.InMemoryLearnerDirectory;
import io.opentelemetry.api.common.Attributes;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.SpanKind;
import io.opentelemetry.api.trace.StatusCode;
import io.opentelemetry.sdk.trace.data.SpanData;
import java.lang.reflect.Proxy;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/** H2-03: one INTERNAL span per decision, with closed-set attributes only; behaviour unchanged. */
class SecuredWaitlistServiceTracingTest {
    private static final String SECRET_ID = "learner-4711-secret";
    private static final Principal ADMIN = new Principal("admin-subject-secret", Set.of(Role.ADMIN));
    private static final Principal LEARNER = new Principal(SECRET_ID, Set.of(Role.LEARNER));

    private final TestTelemetry t = new TestTelemetry();
    private final InMemoryLearnerDirectory directory = new InMemoryLearnerDirectory();
    private final SecuredWaitlistService secured = new SecuredWaitlistService(
            new InMemoryCourseOfferingService(new OfferingConfig("CS201", 1, Set.of("CS101")), directory),
            directory, t.telemetry);

    @AfterEach
    void close() {
        assertFalse(Span.current().getSpanContext().isValid(), "the operation span must not stay current");
        t.close();
    }

    private SpanData only() {
        List<SpanData> spans = t.finished(SpanKind.INTERNAL);
        assertEquals(1, spans.size(), spans.toString());
        return spans.get(0);
    }

    private static Attributes attrs(String operation, String outcome) {
        return Attributes.of(Telemetry.OPERATION, operation, Telemetry.OUTCOME, outcome);
    }

    @Test
    void eachAllowedOperationIsOneSpanWithItsOutcome() {
        secured.putLearner(ADMIN, SECRET_ID, Set.of("CS101"));
        assertEquals((attrs("PUT_LEARNER", "REGISTERED")).asMap(), only().getAttributes().asMap());
        assertEquals("SecuredWaitlistService.PUT_LEARNER", only().getName());
        t.spans.reset();

        secured.enroll(LEARNER, SECRET_ID);
        assertEquals((attrs("ENROLL", "ENROLLED")).asMap(), only().getAttributes().asMap());
        assertEquals("SecuredWaitlistService.ENROLL", only().getName());
        t.spans.reset();

        secured.snapshot(ADMIN);
        assertEquals((attrs("SNAPSHOT", "OK")).asMap(), only().getAttributes().asMap());
        t.spans.reset();

        secured.drop(LEARNER, SECRET_ID);
        assertEquals((attrs("DROP", "DROPPED")).asMap(), only().getAttributes().asMap());
        assertEquals(StatusCode.UNSET, only().getStatus().getStatusCode());
        assertFalse(t.everything().contains(SECRET_ID) || t.everything().contains("admin-subject-secret"), t.everything());
    }

    @Test
    void aStatusReadIsOneSpanWithTheStateAsOutcome() {
        secured.status(LEARNER, SECRET_ID);
        assertEquals((attrs("STATUS", "NOT_PRESENT")).asMap(), only().getAttributes().asMap());
        assertEquals("SecuredWaitlistService.STATUS", only().getName());
        assertEquals(StatusCode.UNSET, only().getStatus().getStatusCode());
        assertFalse(t.everything().contains(SECRET_ID), t.everything());
    }

    @Test
    void aDenialIsOneSpanNamingTheMissingPermissionAndNothingElse() {
        assertThrows(AccessDeniedException.class, () -> secured.enroll(LEARNER, "other-0815-secret"));
        SpanData s = only();
        assertEquals("SecuredWaitlistService.ENROLL", s.getName());
        assertEquals((Attributes.of(Telemetry.OPERATION, "ENROLL", Telemetry.OUTCOME, "DENIED",
                Telemetry.MISSING_PERMISSION, "ENROLLMENT_ANY")).asMap(), s.getAttributes().asMap());
        assertTrue(s.getEvents().isEmpty());
        assertFalse(t.everything().contains("other-0815-secret") || t.everything().contains(SECRET_ID));
    }

    @Test
    void invalidLearnerInputIsAFailedSpanWithTheClassNameOnly() {
        assertThrows(IllegalArgumentException.class, () -> secured.putLearner(ADMIN, " " + SECRET_ID, Set.of()));
        SpanData s = only();
        assertEquals("INVALID_REQUEST", s.getAttributes().get(Telemetry.OUTCOME));
        assertEquals(IllegalArgumentException.class.getName(), s.getAttributes().get(Telemetry.ERROR_TYPE));
        assertEquals(StatusCode.ERROR, s.getStatus().getStatusCode());
        assertTrue(s.getEvents().isEmpty(), "no exception event, so no message or stack trace");
    }

    @Test
    void aFailingDelegateWhoseMessageCarriesAnIdNeverLeaksIt() {
        CourseOfferingService failing = (CourseOfferingService) Proxy.newProxyInstance(
                CourseOfferingService.class.getClassLoader(), new Class<?>[] {CourseOfferingService.class},
                (proxy, method, args) -> {
                    throw new IllegalStateException("Learner not on waitlist: " + SECRET_ID);
                });
        var service = new SecuredWaitlistService(failing, directory, t.telemetry);
        IllegalStateException e = assertThrows(IllegalStateException.class, () -> service.drop(ADMIN, SECRET_ID));
        assertTrue(e.getMessage().contains(SECRET_ID), "rethrown unchanged");
        SpanData s = only();
        assertEquals("ERROR", s.getAttributes().get(Telemetry.OUTCOME));
        assertEquals(IllegalStateException.class.getName(), s.getAttributes().get(Telemetry.ERROR_TYPE));
        assertFalse(t.everything().contains(SECRET_ID), t.everything());
        assertFalse(t.everything().contains("not on waitlist"));
    }

    @Test
    @SuppressWarnings("unchecked")
    void theSpanIsCurrentWhileTheDelegateRuns() {
        AtomicReference<String> seen = new AtomicReference<>();
        LearnerRegistry registry = (LearnerRegistry) Proxy.newProxyInstance(LearnerRegistry.class.getClassLoader(),
                new Class<?>[] {LearnerRegistry.class}, (proxy, method, args) -> {
                    seen.set(Span.current().getSpanContext().getSpanId());
                    return directory.registerLearner((String) args[0], (Set<String>) args[1]);
                });
        var service = new SecuredWaitlistService(
                new InMemoryCourseOfferingService(new OfferingConfig("CS201", 1, Set.of()), directory), registry,
                t.telemetry);
        service.putLearner(ADMIN, "s1", Set.of());
        assertEquals(only().getSpanId(), seen.get());
    }

    @Test
    void theTwoArgumentConstructorStillWorksWithoutAnSdk() {
        var plain = new SecuredWaitlistService(
                new InMemoryCourseOfferingService(new OfferingConfig("CS201", 1, Set.of()), directory), directory);
        plain.putLearner(ADMIN, "s1", Set.of());
        assertEquals("ENROLLED", plain.enroll(ADMIN, "s1").status().name());
        assertTrue(t.spans.getFinishedSpanItems().isEmpty(), "the global no-op recorded nothing here");
    }
}
