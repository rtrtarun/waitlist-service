package com.assessment.waitlist.security;

import java.util.EnumMap;
import java.util.EnumSet;
import java.util.Map;
import java.util.Set;

/** The only place the role to permission grant table lives (security-design 5.2, 5.3). Pure and static. */
public final class AccessPolicy {
    private static final Map<Role, Set<Permission>> GRANTS = grants();

    private AccessPolicy() {
    }

    private static Map<Role, Set<Permission>> grants() {
        Map<Role, Set<Permission>> map = new EnumMap<>(Role.class);
        map.put(Role.LEARNER, Set.copyOf(EnumSet.of(Permission.ENROLLMENT_SELF)));
        map.put(Role.REGISTRAR, Set.copyOf(EnumSet.of(
                Permission.OFFERING_READ, Permission.ENROLLMENT_SELF, Permission.ENROLLMENT_ANY)));
        map.put(Role.ADMIN, Set.copyOf(EnumSet.allOf(Permission.class)));
        return map;
    }

    /** Union of the permissions of all the principal's roles. */
    public static Set<Permission> permissionsOf(Principal principal) {
        EnumSet<Permission> result = EnumSet.noneOf(Permission.class);
        for (Role role : principal.roles()) {
            result.addAll(GRANTS.get(role));
        }
        return Set.copyOf(result);
    }

    public static boolean canViewOffering(Principal principal) {
        return permissionsOf(principal).contains(Permission.OFFERING_READ);
    }

    /**
     * True iff the principal has ENROLLMENT_ANY, or has ENROLLMENT_SELF and the subject equals
     * learnerId exactly (case-sensitive, no trimming or normalisation). A null target is never allowed.
     */
    public static boolean canActOnEnrollment(Principal principal, String learnerId) {
        Set<Permission> permissions = permissionsOf(principal);
        if (permissions.contains(Permission.ENROLLMENT_ANY)) {
            return true;
        }
        return permissions.contains(Permission.ENROLLMENT_SELF)
                && learnerId != null
                && principal.subject().equals(learnerId);
    }

    /**
     * The permission that would allow the principal to act on learnerId, for logging a denial: ENROLLMENT_SELF when
     * learnerId is the principal's own id (same exact comparison as {@link #canActOnEnrollment}), otherwise
     * ENROLLMENT_ANY (also for a null learnerId). Meaningful only when canActOnEnrollment is false; it never decides.
     */
    public static Permission missingEnrollmentPermission(Principal principal, String learnerId) {
        return principal.subject().equals(learnerId) ? Permission.ENROLLMENT_SELF : Permission.ENROLLMENT_ANY;
    }

    public static boolean canManageLearners(Principal principal) {
        return permissionsOf(principal).contains(Permission.LEARNER_MANAGE);
    }

    /** True when the principal can fill open seats from the waitlist: the same grant as acting for any learner. */
    public static boolean canFillSeats(Principal principal) {
        return permissionsOf(principal).contains(Permission.ENROLLMENT_ANY);
    }

    /** True when the principal can change the offering definition (capacity). */
    public static boolean canManageOffering(Principal principal) {
        return permissionsOf(principal).contains(Permission.OFFERING_MANAGE);
    }
}
