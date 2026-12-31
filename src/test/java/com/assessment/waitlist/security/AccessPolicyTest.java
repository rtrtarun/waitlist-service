package com.assessment.waitlist.security;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.HashSet;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.Test;

class AccessPolicyTest {
    private static Principal p(String sub, Role... roles) {
        return new Principal(sub, Set.of(roles));
    }

    @Test
    void learnerMatrix() {
        Principal a = p("a", Role.LEARNER);
        assertEquals(Set.of(Permission.ENROLLMENT_SELF), AccessPolicy.permissionsOf(a));
        assertFalse(AccessPolicy.canViewOffering(a));
        assertFalse(AccessPolicy.canManageLearners(a));
        assertFalse(AccessPolicy.canFillSeats(a));
        assertFalse(AccessPolicy.canManageOffering(a));
        assertTrue(AccessPolicy.canActOnEnrollment(a, "a"));
        assertFalse(AccessPolicy.canActOnEnrollment(a, "b"));
    }

    @Test
    void registrarMatrix() {
        Principal r = p("r", Role.REGISTRAR);
        assertEquals(Set.of(Permission.OFFERING_READ, Permission.ENROLLMENT_SELF, Permission.ENROLLMENT_ANY),
                AccessPolicy.permissionsOf(r));
        assertTrue(AccessPolicy.canViewOffering(r));
        assertFalse(AccessPolicy.canManageLearners(r));
        assertTrue(AccessPolicy.canFillSeats(r));
        assertFalse(AccessPolicy.canManageOffering(r));
        assertTrue(AccessPolicy.canActOnEnrollment(r, "someone-else"));
    }

    @Test
    void adminMatrix() {
        Principal x = p("x", Role.ADMIN);
        assertEquals(Set.of(Permission.values()), AccessPolicy.permissionsOf(x));
        assertTrue(AccessPolicy.canViewOffering(x));
        assertTrue(AccessPolicy.canManageLearners(x));
        assertTrue(AccessPolicy.canFillSeats(x));
        assertTrue(AccessPolicy.canManageOffering(x));
        assertTrue(AccessPolicy.canActOnEnrollment(x, "someone-else"));
    }

    @Test
    void multiRoleIsUnion() {
        Principal both = p("a", Role.LEARNER, Role.REGISTRAR);
        assertTrue(AccessPolicy.canActOnEnrollment(both, "other"));
        assertTrue(AccessPolicy.canViewOffering(both));
        assertFalse(AccessPolicy.canManageLearners(both));
        Principal all = p("a", Role.LEARNER, Role.REGISTRAR, Role.ADMIN);
        assertEquals(Set.of(Permission.values()), AccessPolicy.permissionsOf(all));
    }

    @Test
    void noRolesGrantsNothing() {
        Principal none = new Principal("a", Set.of());
        assertTrue(AccessPolicy.permissionsOf(none).isEmpty());
        assertFalse(AccessPolicy.canViewOffering(none));
        assertFalse(AccessPolicy.canManageLearners(none));
        assertFalse(AccessPolicy.canFillSeats(none));
        assertFalse(AccessPolicy.canManageOffering(none));
        assertFalse(AccessPolicy.canActOnEnrollment(none, "a"));
    }

    @Test
    void ownershipIsExact() {
        Principal a = p("Alice", Role.LEARNER);
        assertTrue(AccessPolicy.canActOnEnrollment(a, "Alice"));
        assertFalse(AccessPolicy.canActOnEnrollment(a, "alice"));
        assertFalse(AccessPolicy.canActOnEnrollment(a, " Alice"));
        assertFalse(AccessPolicy.canActOnEnrollment(a, "Alice "));
        assertFalse(AccessPolicy.canActOnEnrollment(a, ""));
        assertFalse(AccessPolicy.canActOnEnrollment(a, null));
    }

    @Test
    void ownershipDoesNotTrimTheSubject() {
        Principal spaced = p(" a", Role.LEARNER);
        assertTrue(AccessPolicy.canActOnEnrollment(spaced, " a"));
        assertFalse(AccessPolicy.canActOnEnrollment(spaced, "a"));
    }

    @Test
    void missingEnrollmentPermissionNamesWhatWouldAllowTheCall() {
        Principal none = new Principal("a", Set.of());
        assertEquals(Permission.ENROLLMENT_SELF, AccessPolicy.missingEnrollmentPermission(none, "a"));
        assertEquals(Permission.ENROLLMENT_ANY, AccessPolicy.missingEnrollmentPermission(none, "b"));
        Principal learner = p("Alice", Role.LEARNER);
        assertEquals(Permission.ENROLLMENT_ANY, AccessPolicy.missingEnrollmentPermission(learner, "alice"));
        assertEquals(Permission.ENROLLMENT_ANY, AccessPolicy.missingEnrollmentPermission(learner, " Alice"));
        assertEquals(Permission.ENROLLMENT_ANY, AccessPolicy.missingEnrollmentPermission(learner, ""));
        assertEquals(Permission.ENROLLMENT_ANY, AccessPolicy.missingEnrollmentPermission(learner, null));
        // Same exact comparison as canActOnEnrollment: the label is SELF exactly where ownership would hold.
        for (String target : new String[] {"Alice", "alice", " Alice", "Alice ", "", null}) {
            assertEquals(AccessPolicy.canActOnEnrollment(learner, target),
                    AccessPolicy.missingEnrollmentPermission(learner, target) == Permission.ENROLLMENT_SELF);
        }
    }

    @Test
    void principalValidatesAndCopies() {
        assertThrows(IllegalArgumentException.class, () -> new Principal(null, Set.of()));
        assertThrows(IllegalArgumentException.class, () -> new Principal("", Set.of()));
        assertThrows(IllegalArgumentException.class, () -> new Principal("  ", Set.of()));
        assertThrows(IllegalArgumentException.class, () -> new Principal("a", null));
        Set<Role> mutable = new HashSet<>(Set.of(Role.LEARNER));
        Principal principal = new Principal("a", mutable);
        mutable.add(Role.ADMIN);
        assertEquals(Set.of(Role.LEARNER), principal.roles());
        assertThrows(UnsupportedOperationException.class, () -> principal.roles().add(Role.ADMIN));
    }

    @Test
    void roleParseIsLenient() {
        assertEquals(Optional.of(Role.ADMIN), Role.parse("ADMIN"));
        assertEquals(Optional.of(Role.REGISTRAR), Role.parse(" registrar "));
        assertEquals(Optional.empty(), Role.parse("root"));
        assertEquals(Optional.empty(), Role.parse(""));
        assertEquals(Optional.empty(), Role.parse(null));
    }
}
