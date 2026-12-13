package com.assessment.waitlist.architecture;

import static com.tngtech.archunit.core.domain.JavaModifier.SYNCHRONIZED;
import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;
import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noCodeUnits;
import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noMethods;
import static com.tngtech.archunit.library.dependencies.SlicesRuleDefinition.slices;

import com.tngtech.archunit.core.domain.JavaClass;
import com.tngtech.archunit.core.domain.JavaCodeUnit;
import com.tngtech.archunit.core.domain.JavaFieldAccess;
import com.tngtech.archunit.base.DescribedPredicate;
import com.tngtech.archunit.core.importer.ImportOption;
import com.tngtech.archunit.junit.AnalyzeClasses;
import com.tngtech.archunit.junit.ArchTest;
import com.tngtech.archunit.lang.ArchCondition;
import com.tngtech.archunit.lang.ArchRule;
import com.tngtech.archunit.lang.ConditionEvents;
import com.tngtech.archunit.lang.SimpleConditionEvent;

/**
 * Architecture rules, test-strategy 6.6 (T-06). Rule numbers match that section. Only production classes are
 * analysed. "Depends on" means any reference: a field, parameter, return type, call, or inheritance. A rule that
 * fails on existing code is reported, never weakened (README section 6).
 */
@AnalyzeClasses(packages = "com.assessment.waitlist", importOptions = ImportOption.DoNotIncludeTests.class)
class ArchitectureTest {

    private static final String BASE = "com.assessment.waitlist";
    private static final String MODEL = BASE + ".model..";
    private static final String API = BASE + ".api..";
    private static final String SERVICE = BASE + ".service..";
    private static final String PERSISTENCE = BASE + ".persistence..";
    private static final String SECURITY = BASE + ".security..";
    private static final String HTTP = BASE + ".http..";
    private static final String CLI = BASE + ".cli..";
    private static final String LOGGING = BASE + ".logging..";

    private static final String COMPOSITION_ROOT = BASE + ".http.WaitlistApiApplication";
    private static final String DEV_TOKEN_CLI = BASE + ".security.DevTokenCli";
    private static final String JSON_LOGGING = BASE + ".logging.JsonLogging";
    private static final String SECURED_SERVICE = BASE + ".security.SecuredWaitlistService";
    private static final String ACCESS_POLICY = BASE + ".security.AccessPolicy";

    /** Matches the class itself and its nested classes (Name$Inner). */
    private static DescribedPredicate<JavaClass> classOrNested(String fqn) {
        return DescribedPredicate.describe("class " + fqn + " or a class nested in it",
                c -> c.getName().equals(fqn) || c.getName().startsWith(fqn + "$"));
    }

    /**
     * Matches a code unit that reads System.out or System.err, or the raw FileDescriptor.out or FileDescriptor.err
     * (ArchUnit has no built-in for code units). The descriptors are covered so that writing to the process's output
     * cannot bypass the rule; the one deliberate user is {@code JsonLogging} (see rule 10).
     */
    private static ArchCondition<JavaCodeUnit> accessSystemOutOrErr() {
        return new ArchCondition<>("access System.out, System.err, FileDescriptor.out or FileDescriptor.err") {
            @Override
            public void check(JavaCodeUnit unit, ConditionEvents events) {
                for (JavaFieldAccess access : unit.getFieldAccesses()) {
                    if ((access.getTarget().getOwner().isEquivalentTo(System.class)
                            || access.getTarget().getOwner().isEquivalentTo(java.io.FileDescriptor.class))
                            && (access.getTarget().getName().equals("out")
                                    || access.getTarget().getName().equals("err"))) {
                        events.add(SimpleConditionEvent.satisfied(unit, access.getDescription()));
                    }
                }
            }
        };
    }

    // 1. model depends on no other project package.
    @ArchTest
    static final ArchRule rule1_model_depends_on_no_other_project_package =
            noClasses().that().resideInAPackage(MODEL)
                    .should().dependOnClassesThat().resideInAnyPackage(API, SERVICE, PERSISTENCE, SECURITY, HTTP, CLI, LOGGING);

    // 2. api depends only on model.
    @ArchTest
    static final ArchRule rule2_api_depends_only_on_model =
            noClasses().that().resideInAPackage(API)
                    .should().dependOnClassesThat().resideInAnyPackage(SERVICE, PERSISTENCE, SECURITY, HTTP, CLI, LOGGING);

    // 3. service depends only on api and model.
    @ArchTest
    static final ArchRule rule3_service_depends_only_on_api_and_model =
            noClasses().that().resideInAPackage(SERVICE)
                    .should().dependOnClassesThat().resideInAnyPackage(PERSISTENCE, SECURITY, HTTP, CLI, LOGGING);

    // 4. persistence depends only on api and model (plus JDBC and HikariCP, which are not project packages).
    @ArchTest
    static final ArchRule rule4_persistence_depends_only_on_api_and_model =
            noClasses().that().resideInAPackage(PERSISTENCE)
                    .should().dependOnClassesThat().resideInAnyPackage(SERVICE, SECURITY, HTTP, CLI, LOGGING);

    // 5. security does not depend on http, persistence or com.sun.net.httpserver.
    @ArchTest
    static final ArchRule rule5_security_is_independent_of_http_and_persistence =
            noClasses().that().resideInAPackage(SECURITY)
                    .should().dependOnClassesThat().resideInAnyPackage(HTTP, PERSISTENCE, "com.sun.net.httpserver..");

    // 6. http does not depend on persistence or service, except the composition root.
    @ArchTest
    static final ArchRule rule6_http_does_not_depend_on_persistence_or_service_except_composition_root =
            noClasses().that().resideInAPackage(HTTP)
                    .and(DescribedPredicate.not(classOrNested(COMPOSITION_ROOT)))
                    .should().dependOnClassesThat().resideInAnyPackage(PERSISTENCE, SERVICE);

    // 7. http classes other than the composition root do not use CourseOfferingService or LearnerRegistry; only
    //    SecuredWaitlistService does (security-design SD6).
    @ArchTest
    static final ArchRule rule7_http_reaches_the_domain_only_through_the_secured_service =
            noClasses().that().resideInAPackage(HTTP)
                    .and(DescribedPredicate.not(classOrNested(COMPOSITION_ROOT)))
                    .should().dependOnClassesThat().haveFullyQualifiedName(BASE + ".api.CourseOfferingService")
                    .orShould().dependOnClassesThat().haveFullyQualifiedName(BASE + ".api.LearnerRegistry");

    // 8. Only SecuredWaitlistService (and tests, which are not analysed) uses AccessPolicy.
    @ArchTest
    static final ArchRule rule8_only_the_secured_service_uses_access_policy =
            noClasses()
                    .that(DescribedPredicate.not(classOrNested(SECURED_SERVICE)))
                    .and(DescribedPredicate.not(classOrNested(ACCESS_POLICY)))
                    .should().dependOnClassesThat(classOrNested(ACCESS_POLICY));

    // 9. No synchronized methods in service; the lock is a ReentrantLock. ArchUnit cannot see synchronized blocks:
    //    the review covers those.
    @ArchTest
    static final ArchRule rule9_service_has_no_synchronized_methods =
            noMethods().that().areDeclaredInClassesThat().resideInAPackage(SERVICE)
                    .should().haveModifier(SYNCHRONIZED);

    // 10. No System.out, System.err, FileDescriptor.out or FileDescriptor.err outside cli, DevTokenCli, main methods
    //     and JsonLogging. JsonLogging is exempt by name on purpose: it is the one class that writes the JSON log
    //     lines to the process's standard output, and it does so through FileDescriptor.out (raw bytes, no
    //     System.out PrintStream lock) deliberately.
    @ArchTest
    static final ArchRule rule10_no_system_out_or_err_outside_cli_dev_token_cli_and_main =
            noCodeUnits()
                    .that().areDeclaredInClassesThat().resideOutsideOfPackage(CLI)
                    .and().areDeclaredInClassesThat(DescribedPredicate.not(classOrNested(DEV_TOKEN_CLI)))
                    .and().areDeclaredInClassesThat(DescribedPredicate.not(classOrNested(JSON_LOGGING)))
                    .and(DescribedPredicate.not(
                            DescribedPredicate.<JavaCodeUnit>describe("main methods", u -> u.getName().equals("main"))))
                    .should(accessSystemOutOrErr());

    // 12. logging depends on no other project package (it is a leaf: the JDK only).
    @ArchTest
    static final ArchRule rule12_logging_depends_on_no_other_project_package =
            noClasses().that().resideInAPackage(LOGGING)
                    .should().dependOnClassesThat().resideInAnyPackage(MODEL, API, SERVICE, PERSISTENCE, SECURITY, HTTP, CLI);

    // 11. No package cycles among the project's packages.
    @ArchTest
    static final ArchRule rule11_no_package_cycles =
            slices().matching(BASE + ".(*)..").should().beFreeOfCycles();

    // H2-03: telemetry stays at the edges. Separate rules, so rules 1 to 4 keep the wording of test-strategy 6.6.
    private static final String OBSERVABILITY_PACKAGE = BASE + ".observability..";
    private static final String LOGGING_PACKAGE = BASE + ".logging..";

    // 12. model, api, service and persistence do not depend on observability (counted at the HTTP and secured
    //     service boundary, from the result records).
    @ArchTest
    static final ArchRule rule12_domain_and_persistence_do_not_depend_on_observability =
            noClasses().that().resideInAnyPackage(MODEL, API, SERVICE, PERSISTENCE)
                    .should().dependOnClassesThat().resideInAPackage(OBSERVABILITY_PACKAGE);

    // 13. observability depends on no project package except model.
    @ArchTest
    static final ArchRule rule13_observability_depends_only_on_model =
            noClasses().that().resideInAPackage(OBSERVABILITY_PACKAGE)
                    .should().dependOnClassesThat().resideInAnyPackage(
                            API, SERVICE, PERSISTENCE, SECURITY, HTTP, CLI, LOGGING_PACKAGE);
}
