package com.assessment.waitlist.security;

import com.assessment.waitlist.api.CourseOfferingService;
import com.assessment.waitlist.api.LearnerRegistry;
import com.assessment.waitlist.model.DropResult;
import com.assessment.waitlist.model.EnrollResult;
import com.assessment.waitlist.model.Learner;
import com.assessment.waitlist.model.OfferingSnapshot;
import java.lang.System.Logger.Level;
import java.util.Objects;
import java.util.Set;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * Application-layer enforcement (security-design 5.5 steps 6 and 7, SD6): every operation asks {@link AccessPolicy}
 * first and only then delegates to the unchanged domain services. A denial throws {@link AccessDeniedException} before
 * any domain call, so it changes nothing. Protocol-neutral: any adapter calls these methods with the authenticated
 * {@link Principal}.
 *
 * <p>Each call writes exactly one decision line (security-design 8) with the fields {@code subject},
 * {@code operation}, {@code target} and {@code outcome} ({@code DENIED} plus the missing {@code permission}, or the
 * domain result). Caller-controlled values pass through {@link LogSanitizer}. Denials and mutations log at INFO,
 * successful reads at DEBUG.
 *
 * <p>Stateless apart from its two final delegates, so it is thread-safe whenever they are. The policy check reads only
 * the immutable principal and the target id, never mutable state, so nothing it checked can change before the
 * delegate runs.
 */
public final class SecuredWaitlistService {
    private static final System.Logger LOG = System.getLogger(SecuredWaitlistService.class.getName());

    /** Written as {@code target} for operations that have none (the snapshot). Unquoted, so never a learner id. */
    private static final String NO_TARGET = "-";

    /** Operation names written to the decision log (security-design 8). */
    private enum Operation {
        SNAPSHOT, ENROLL, DROP, PUT_LEARNER
    }

    private final CourseOfferingService offering;
    private final LearnerRegistry learners;

    public SecuredWaitlistService(CourseOfferingService offering, LearnerRegistry learners) {
        this.offering = Objects.requireNonNull(offering, "offering must not be null");
        this.learners = Objects.requireNonNull(learners, "learners must not be null");
    }

    /** Offering snapshot; needs {@link Permission#OFFERING_READ}. */
    public OfferingSnapshot snapshot(Principal principal) {
        requirePrincipal(principal);
        if (!AccessPolicy.canViewOffering(principal)) {
            throw deny(principal, Operation.SNAPSHOT, NO_TARGET, Permission.OFFERING_READ);
        }
        return run(principal, Operation.SNAPSHOT, NO_TARGET, Level.DEBUG, offering::getSnapshot, s -> "OK");
    }

    /** Enroll {@code learnerId}; needs ownership of that id ({@link Permission#ENROLLMENT_SELF}) or ENROLLMENT_ANY. */
    public EnrollResult enroll(Principal principal, String learnerId) {
        requirePrincipal(principal);
        String target = LogSanitizer.quote(learnerId);
        if (!AccessPolicy.canActOnEnrollment(principal, learnerId)) {
            throw deny(principal, Operation.ENROLL, target, missingEnrollmentPermission(principal, learnerId));
        }
        return run(principal, Operation.ENROLL, target, Level.INFO,
                () -> offering.enroll(learnerId), r -> r.status().name());
    }

    /** Drop {@code learnerId}; needs ownership of that id ({@link Permission#ENROLLMENT_SELF}) or ENROLLMENT_ANY. */
    public DropResult drop(Principal principal, String learnerId) {
        requirePrincipal(principal);
        String target = LogSanitizer.quote(learnerId);
        if (!AccessPolicy.canActOnEnrollment(principal, learnerId)) {
            throw deny(principal, Operation.DROP, target, missingEnrollmentPermission(principal, learnerId));
        }
        return run(principal, Operation.DROP, target, Level.INFO,
                () -> offering.drop(learnerId), r -> r.status().name());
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

    private static void requirePrincipal(Principal principal) {
        Objects.requireNonNull(principal, "principal must not be null");
    }

    /**
     * Log label only (AccessPolicy already made the decision): the permission that would have allowed the call.
     * Acting on one's own id needs ENROLLMENT_SELF; acting on any other id, or a null id, needs ENROLLMENT_ANY.
     */
    private static Permission missingEnrollmentPermission(Principal principal, String learnerId) {
        return principal.subject().equals(learnerId) ? Permission.ENROLLMENT_SELF : Permission.ENROLLMENT_ANY;
    }

    private static AccessDeniedException deny(Principal principal, Operation operation, String target,
                                              Permission missing) {
        log(Level.INFO, principal, operation, target, "DENIED permission=" + missing.name());
        return new AccessDeniedException(missing);
    }

    /**
     * Runs the allowed delegate and writes the single decision line. If the delegate throws, the line still gets
     * written once ({@code INVALID_REQUEST} for an IllegalArgumentException, {@code ERROR} otherwise) and the exception
     * is rethrown unchanged. Its message is never logged: it may carry an unsanitized id.
     */
    private static <T> T run(Principal principal, Operation operation, String target, Level level,
                             Supplier<T> delegate, Function<T, String> outcome) {
        T result;
        try {
            result = delegate.get();
        } catch (IllegalArgumentException e) {
            log(level, principal, operation, target, "INVALID_REQUEST");
            throw e;
        } catch (RuntimeException e) {
            log(level, principal, operation, target, "ERROR");
            throw e;
        }
        log(level, principal, operation, target, outcome.apply(result));
        return result;
    }

    private static void log(Level level, Principal principal, Operation operation, String target, String outcome) {
        LOG.log(level, () -> "access decision subject=" + LogSanitizer.quote(principal.subject())
                + " operation=" + operation.name()
                + " target=" + target
                + " outcome=" + outcome);
    }
}
