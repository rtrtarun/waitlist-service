package com.assessment.waitlist.security;

import com.assessment.waitlist.api.CourseOfferingService;
import com.assessment.waitlist.api.IdempotentOfferingService;
import com.assessment.waitlist.api.LearnerRegistry;
import com.assessment.waitlist.model.CapacityResult;
import com.assessment.waitlist.model.DropResult;
import com.assessment.waitlist.model.EnrollResult;
import com.assessment.waitlist.model.IdempotencyContext;
import com.assessment.waitlist.model.IdempotentOutcome;
import com.assessment.waitlist.model.Learner;
import com.assessment.waitlist.model.OfferingSnapshot;
import com.assessment.waitlist.model.OfferingSummary;
import com.assessment.waitlist.model.PromotionResult;
import com.assessment.waitlist.model.StoredResponse;
import com.assessment.waitlist.model.RegistrationStatus;
import com.assessment.waitlist.model.WaitlistPage;
import com.assessment.waitlist.observability.Telemetry;
import java.lang.System.Logger.Level;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.regex.Pattern;

/**
 * Application-layer enforcement (security-design 5.5 steps 6 and 7, SD6): every operation asks {@link AccessPolicy}
 * first and only then delegates to the unchanged domain services. A denial throws {@link AccessDeniedException} before
 * any domain call, so it changes nothing. Protocol-neutral: any adapter calls these methods with the authenticated
 * {@link Principal}.
 *
 * <p>Each call writes exactly one decision line (security-design 8), on every path, with the fields {@code subject},
 * {@code operation}, {@code target} and {@code outcome} ({@code DENIED} plus the missing {@code permission}, or the
 * domain result). Caller-controlled values pass through {@link LogSanitizer}. Denials and mutations log at INFO,
 * successful reads at DEBUG; a failed delegate logs at INFO ({@code INVALID_REQUEST}) or WARNING ({@code ERROR})
 * whatever the operation.
 *
 * <p>Tracing (H2-03): each decision is also an INTERNAL span {@code SecuredWaitlistService.<OPERATION>} (around the
 * delegate when allowed, instant when denied) labelled with the same operation and outcome words as the decision line
 * and the missing permission on a denial: closed sets only, never the subject, the target or an exception message.
 * A no-op unless the OpenTelemetry agent (or a test SDK) is installed.
 *
 * <p>Stateless apart from its final delegates, so it is thread-safe whenever they are. The policy check reads only
 * the immutable principal and the target id, never mutable state, so nothing it checked can change before the
 * delegate runs.
 */
public final class SecuredWaitlistService {
    private static final System.Logger LOG = System.getLogger(SecuredWaitlistService.class.getName());

    /** Written as {@code target} for operations that have none (the snapshot). Unquoted, so never a learner id. */
    private static final String NO_TARGET = "-";

    /** Operation names written to the decision log (security-design 8; WAITLIST_PAGE and SUMMARY from H2-01, STATUS from S1-10). */
    private enum Operation {
        SNAPSHOT, WAITLIST_PAGE, SUMMARY, STATUS, ENROLL, DROP, PUT_LEARNER, FILL_SEATS, CHANGE_CAPACITY
    }

    /** Span name prefix; the operation's enum name completes it. */
    private static final String SPAN_PREFIX = "SecuredWaitlistService.";

    private final CourseOfferingService offering;
    private final LearnerRegistry learners;
    private final Telemetry telemetry;

    /** Traces into {@link Telemetry#global()}: the OpenTelemetry agent's SDK if attached, else a no-op. */
    public SecuredWaitlistService(CourseOfferingService offering, LearnerRegistry learners) {
        this(offering, learners, Telemetry.global());
    }

    public SecuredWaitlistService(CourseOfferingService offering, LearnerRegistry learners, Telemetry telemetry) {
        this.offering = Objects.requireNonNull(offering, "offering must not be null");
        this.learners = Objects.requireNonNull(learners, "learners must not be null");
        this.telemetry = Objects.requireNonNull(telemetry, "telemetry must not be null");
    }

    /** Offering snapshot; needs {@link Permission#OFFERING_READ}. */
    public OfferingSnapshot snapshot(Principal principal) {
        requirePrincipal(principal);
        if (!AccessPolicy.canViewOffering(principal)) {
            throw deny(principal, Operation.SNAPSHOT, NO_TARGET, Permission.OFFERING_READ);
        }
        return run(principal, Operation.SNAPSHOT, NO_TARGET, Level.DEBUG, offering::getSnapshot, s -> "OK");
    }

    /**
     * One page of the waitlist; needs {@link Permission#OFFERING_READ} (H2-01). The permission is checked first, so a
     * caller without it is denied whatever the paging arguments; invalid arguments then come back from the domain as
     * {@code INVALID_REQUEST}, logged as the outcome.
     */
    public WaitlistPage waitlistPage(Principal principal, long after, int limit) {
        requirePrincipal(principal);
        if (!AccessPolicy.canViewOffering(principal)) {
            throw deny(principal, Operation.WAITLIST_PAGE, NO_TARGET, Permission.OFFERING_READ);
        }
        return run(principal, Operation.WAITLIST_PAGE, NO_TARGET, Level.DEBUG,
                () -> offering.getWaitlistPage(after, limit), p -> p.status().name());
    }

    /** Counts-only summary of the offering; needs {@link Permission#OFFERING_READ} (H2-01). */
    public OfferingSummary summary(Principal principal) {
        requirePrincipal(principal);
        if (!AccessPolicy.canViewOffering(principal)) {
            throw deny(principal, Operation.SUMMARY, NO_TARGET, Permission.OFFERING_READ);
        }
        return run(principal, Operation.SUMMARY, NO_TARGET, Level.DEBUG, offering::getSummary, s -> "OK");
    }

    /**
     * One learner's own standing (security-design 13); same ownership rule as enroll and drop: ownership of that id
     * ({@link Permission#ENROLLMENT_SELF}) or ENROLLMENT_ANY. Checked before the domain sees the id.
     */
    public RegistrationStatus status(Principal principal, String learnerId) {
        requirePrincipal(principal);
        String target = LogSanitizer.quote(learnerId);
        if (!AccessPolicy.canActOnEnrollment(principal, learnerId)) {
            throw deny(principal, Operation.STATUS, target,
                    AccessPolicy.missingEnrollmentPermission(principal, learnerId));
        }
        return run(principal, Operation.STATUS, target, Level.DEBUG,
                () -> offering.statusOf(learnerId), s -> s.state().name());
    }

    /** Enroll {@code learnerId}; needs ownership of that id ({@link Permission#ENROLLMENT_SELF}) or ENROLLMENT_ANY. */
    public EnrollResult enroll(Principal principal, String learnerId) {
        String target = authorizeEnrollment(principal, Operation.ENROLL, learnerId);
        return run(principal, Operation.ENROLL, target, Level.INFO,
                () -> offering.enroll(learnerId), r -> r.status().name());
    }

    /** Drop {@code learnerId}; needs ownership of that id ({@link Permission#ENROLLMENT_SELF}) or ENROLLMENT_ANY. */
    public DropResult drop(Principal principal, String learnerId) {
        String target = authorizeEnrollment(principal, Operation.DROP, learnerId);
        return run(principal, Operation.DROP, target, Level.INFO,
                () -> offering.drop(learnerId), r -> r.status().name());
    }

    /** 1 to 255 visible ASCII characters (no space, no control character). */
    private static final Pattern IDEMPOTENCY_KEY = Pattern.compile("[\\x21-\\x7E]{1,255}");

    /**
     * {@link #enroll} for a request with an Idempotency-Key (H2-07). The permission check comes first, on every call,
     * so a stored response is only reached by a caller who may act on that learner now; and the stored scope starts
     * with the caller's own subject, so it is only the response to the caller's own earlier request.
     *
     * @param keys every Idempotency-Key value the request carried; checked only after the permission, so a caller
     *             without it is denied whatever the key looks like
     * @throws InvalidIdempotencyKeyException if there is not exactly one well-formed key (nothing runs)
     * @throws IllegalStateException if the offering service cannot store responses (nothing runs)
     */
    public IdempotentOutcome<EnrollResult> enroll(Principal principal, String learnerId, List<String> keys,
                                                  String requestHash, Function<EnrollResult, StoredResponse> encoder) {
        String target = authorizeEnrollment(principal, Operation.ENROLL, learnerId);
        return run(principal, Operation.ENROLL, target, Level.INFO,
                () -> idempotent().enroll(learnerId,
                        context(principal, Operation.ENROLL, learnerId, keys, requestHash), encoder),
                o -> label(o, r -> r.status().name()));
    }

    /** {@link #drop} for a request with an Idempotency-Key; as {@link #enroll(Principal, String, List, String, Function)}. */
    public IdempotentOutcome<DropResult> drop(Principal principal, String learnerId, List<String> keys,
                                              String requestHash, Function<DropResult, StoredResponse> encoder) {
        String target = authorizeEnrollment(principal, Operation.DROP, learnerId);
        return run(principal, Operation.DROP, target, Level.INFO,
                () -> idempotent().drop(learnerId,
                        context(principal, Operation.DROP, learnerId, keys, requestHash), encoder),
                o -> label(o, r -> r.status().name()));
    }

    /** Validates the key and builds the scope from the caller's own subject. */
    private static IdempotencyContext context(Principal principal, Operation operation, String learnerId,
                                              List<String> keys, String requestHash) {
        if (keys == null || keys.size() != 1 || keys.get(0) == null
                || !IDEMPOTENCY_KEY.matcher(keys.get(0)).matches()) {
            throw new InvalidIdempotencyKeyException();
        }
        return IdempotencyContext.of(principal.subject(), operation.name(), learnerId, keys.get(0), requestHash);
    }

    /** Returns the sanitized log target, or throws after logging the denial. */
    private String authorizeEnrollment(Principal principal, Operation operation, String learnerId) {
        requirePrincipal(principal);
        String target = LogSanitizer.quote(learnerId);
        if (!AccessPolicy.canActOnEnrollment(principal, learnerId)) {
            throw deny(principal, operation, target,
                    AccessPolicy.missingEnrollmentPermission(principal, learnerId));
        }
        return target;
    }

    private IdempotentOfferingService idempotent() {
        if (offering instanceof IdempotentOfferingService service) {
            return service;
        }
        throw new IllegalStateException("the offering service cannot store responses");
    }

    private static <R> String label(IdempotentOutcome<R> outcome, Function<R, String> executed) {
        return switch (outcome) {
            case IdempotentOutcome.Executed<R> e -> executed.apply(e.result());
            case IdempotentOutcome.Replayed<R> ignored -> "REPLAYED";
            case IdempotentOutcome.KeyReused<R>() -> "KEY_REUSED";
        };
    }

    /**
     * Create or replace a learner record; needs {@link Permission#LEARNER_MANAGE}. Invalid input keeps the registry's
     * behaviour: the {@link IllegalArgumentException} from {@link LearnerRegistry#registerLearner} is rethrown as is.
     */
    public Learner putLearner(Principal principal, String learnerId, Set<String> completedCourses) {
        requirePrincipal(principal);
        String target = LogSanitizer.quote(learnerId);
        if (!AccessPolicy.canManageLearners(principal)) {
            throw deny(principal, Operation.PUT_LEARNER, target, Permission.LEARNER_MANAGE);
        }
        return run(principal, Operation.PUT_LEARNER, target, Level.INFO,
                () -> learners.registerLearner(learnerId, completedCourses), l -> "REGISTERED");
    }

    /**
     * Fills open seats from the waitlist; needs {@link Permission#ENROLLMENT_ANY} (registrar and admin), because it
     * enrolls learners other than the caller. One domain call.
     */
    public PromotionResult fillOpenSeats(Principal principal) {
        requirePrincipal(principal);
        if (!AccessPolicy.canFillSeats(principal)) {
            throw deny(principal, Operation.FILL_SEATS, NO_TARGET, Permission.ENROLLMENT_ANY);
        }
        return run(principal, Operation.FILL_SEATS, NO_TARGET, Level.INFO, offering::fillOpenSeats,
                r -> "PROMOTED=" + r.promotedLearnerIds().size());
    }

    /** Sets a new capacity; needs {@link Permission#OFFERING_MANAGE} (admin only). One domain call. */
    public CapacityResult changeCapacity(Principal principal, int newCapacity) {
        requirePrincipal(principal);
        if (!AccessPolicy.canManageOffering(principal)) {
            throw deny(principal, Operation.CHANGE_CAPACITY, NO_TARGET, Permission.OFFERING_MANAGE);
        }
        return run(principal, Operation.CHANGE_CAPACITY, NO_TARGET, Level.INFO,
                () -> offering.changeCapacity(newCapacity), r -> r.status().name());
    }

    private static void requirePrincipal(Principal principal) {
        Objects.requireNonNull(principal, "principal must not be null");
    }

    private AccessDeniedException deny(Principal principal, Operation operation, String target, Permission missing) {
        Telemetry.OperationSpan span = telemetry.startOperation(SPAN_PREFIX + operation.name(), operation.name());
        try {
            log(Level.INFO, principal, operation, target, "DENIED permission=" + missing.name());
        } finally {
            span.denied(missing.name());
        }
        return new AccessDeniedException(missing);
    }

    /**
     * Runs the allowed delegate and writes exactly one decision line on every path. Success logs the domain outcome at
     * {@code successLevel}. If anything throws (the delegate, or labelling its result), the line is still written once,
     * whatever the operation: {@code INVALID_REQUEST} at INFO for an IllegalArgumentException, {@code ERROR} at
     * WARNING for any other Throwable (including an Error or an undeclared checked exception). The throwable is
     * rethrown unchanged; its message is never logged, as it may carry an unsanitized id. The operation span covers
     * the delegate and ends with the same outcome word (and only the throwable's class name).
     */
    private <T> T run(Principal principal, Operation operation, String target, Level successLevel,
                      Supplier<T> delegate, Function<T, String> outcome) {
        Telemetry.OperationSpan span = telemetry.startOperation(SPAN_PREFIX + operation.name(), operation.name());
        T result;
        String label;
        try {
            result = delegate.get();
            label = outcome.apply(result);
        } catch (IllegalArgumentException e) {
            decided(span, e, Level.INFO, principal, operation, target, "INVALID_REQUEST");
            throw e;
        } catch (Throwable t) {
            decided(span, t, Level.WARNING, principal, operation, target, "ERROR");
            throw t; // precise rethrow: unchanged, no wrapping
        }
        decided(span, null, successLevel, principal, operation, target, label);
        return result;
    }

    /** Writes the decision line while the operation span is current, then ends the span with the same outcome. */
    private static void decided(Telemetry.OperationSpan span, Throwable failure, Level level, Principal principal,
                                Operation operation, String target, String outcome) {
        try {
            log(level, principal, operation, target, outcome);
        } finally {
            if (failure == null) {
                span.succeeded(outcome);
            } else {
                span.failed(outcome, failure);
            }
        }
    }

    private static void log(Level level, Principal principal, Operation operation, String target, String outcome) {
        LOG.log(level, () -> "access decision subject=" + LogSanitizer.quote(principal.subject())
                + " operation=" + operation.name()
                + " target=" + target
                + " outcome=" + outcome);
    }
}
