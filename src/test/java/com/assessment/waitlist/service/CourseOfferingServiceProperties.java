package com.assessment.waitlist.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.assessment.waitlist.api.CourseOfferingService;
import com.assessment.waitlist.api.LearnerRegistry;
import com.assessment.waitlist.model.DropResult;
import com.assessment.waitlist.model.DropStatus;
import com.assessment.waitlist.model.EnrollResult;
import com.assessment.waitlist.model.EnrollStatus;
import com.assessment.waitlist.model.OfferingConfig;
import com.assessment.waitlist.model.OfferingSnapshot;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.stream.IntStream;
import net.jqwik.api.Arbitraries;
import net.jqwik.api.Arbitrary;
import net.jqwik.api.Combinators;
import net.jqwik.api.ForAll;
import net.jqwik.api.Property;
import net.jqwik.api.Provide;
import net.jqwik.api.RandomDistribution;
import net.jqwik.api.Tuple;
import net.jqwik.api.constraints.IntRange;
import net.jqwik.api.statistics.Statistics;

/**
 * Model-based properties shared by every CourseOfferingService implementation (test-strategy 6.2). Each try
 * generates an offering (capacity 1 to 4, 0 to 2 prerequisites), 3 to 8 learner ids and 1 to 60 actions, replays
 * the actions on the store under test and on {@link ReferenceOffering}, and after every action requires the same
 * result, the same snapshot and the shared invariants. Subclasses set the number of tries with
 * {@code @PropertyDefaults} and supply fresh, empty stores for every try.
 *
 * <p>Generation is sequential: one action at a time on one thread. Concurrency is covered by the shared suite's
 * latch-based tests, T-04 (two service instances on one database) and T-07 (two API containers).
 */
public abstract class CourseOfferingServiceProperties {
    protected static final String OFFERING_ID = "CS201";
    private static final List<String> COURSES = List.of("C1", "C2", "C3");
    private static final int MAX_LEARNERS = 8;
    private static final String EM_SPACE = Character.toString(0x2003); // Unicode whitespace: blank, and stripped
    private static final List<String> INVALID_IDS =
            List.of("", " ", "\t", "\n", EM_SPACE, " s1", "s1 ", " s1 ", "\ts2", "s2" + EM_SPACE,
                    "s\n1", "s\u007F1", "s\u00851", "\u00A0s1", "s1\u00A0");

    /** The shared suite's invariant check, reused rather than re-implemented (test-strategy section 4, item 4). */
    private static final CourseOfferingServiceTest SHARED_SUITE = new CourseOfferingServiceTest() {
        @Override
        protected LearnerRegistry createRegistry() {
            throw new UnsupportedOperationException("used only for assertInvariants");
        }

        @Override
        protected CourseOfferingService createService(int capacity) {
            throw new UnsupportedOperationException("used only for assertInvariants");
        }
    };

    /** Returns an empty learner store for one try. */
    protected abstract LearnerRegistry newRegistry();

    /** Returns an empty offering for one try, reading learners from {@code registry}. */
    protected abstract CourseOfferingService newService(OfferingConfig config, LearnerRegistry registry);

    // ---- properties ----

    @Property
    void storeMatchesReferenceAfterEveryAction(@ForAll("scenarios") Scenario scenario) {
        Run run = start(scenario);
        DropStats stats = new DropStats();
        for (Action action : scenario.actions()) {
            if (run.apply(action) instanceof DropResult d) {
                stats.record(d);
            }
        }
        // Generator health: the promotion gate sits far below its observed rate (about 22%). Skip-and-retain is
        // reported only: random sequences reach it in about 4% of tries (too rare to gate at 100 tries), so the
        // pressure property below is what exercises and gates it.
        Statistics.label("promotion happened").collect(stats.promoted)
                .coverage(c -> c.check(true).percentage(p -> p >= 10));
        Statistics.label("skip-and-retain happened").collect(stats.skipped);
        Statistics.label("skipped learner later promoted").collect(stats.skippedThenPromoted);
    }

    /**
     * Skip-and-retain, checked without the oracle and aimed at: a full offering with two to four learners queued,
     * then a random mix of revokes (of waitlisted learners), re-grants, drops and enrolls. After every drop that
     * frees a seat, the skipped learners are exactly the ones ahead of the promoted learner (all of the waitlist if
     * nobody is promoted), they all stay on the waitlist in their old order, and nobody else moves. The oracle
     * comparison runs on every action as well.
     */
    @Property
    void skippedLearnersKeepTheirPlaceAndCanBePromotedLater(@ForAll("pressureScenarios") PressureScenario scenario) {
        Run run = start(scenario.opening());
        DropStats stats = new DropStats();
        for (Step step : scenario.steps()) {
            OfferingSnapshot before = run.service.getSnapshot();
            Optional<Action> action = step.resolve(before, scenario.learnerIds());
            if (action.isEmpty()) {
                continue;
            }
            Object result = run.apply(action.get());
            if (result instanceof DropResult d && d.status() == DropStatus.DROPPED) {
                stats.record(d);
                OfferingSnapshot after = run.service.getSnapshot();
                List<String> queue = before.waitlistIds();
                int promotedAt = d.promotedLearnerId().map(queue::indexOf).orElse(queue.size());
                assertEquals(queue.subList(0, promotedAt), d.skippedLearnerIds(),
                        "skipped learners are not exactly those ahead of the promoted learner");
                List<String> expectedQueue = new ArrayList<>(queue);
                d.promotedLearnerId().ifPresent(expectedQueue::remove);
                assertEquals(expectedQueue, after.waitlistIds(), "a drop dropped or reordered a waitlisted learner");
            }
        }
        // Observed: skip-and-retain in about 68% of tries, a skipped learner later promoted in about 22%. The gates
        // sit far below that (more than 7 and 4 standard deviations at 100 tries), so they fail only if the
        // generator stops reaching these cases.
        Statistics.label("pressure: skip-and-retain happened").collect(stats.skipped)
                .coverage(c -> c.check(true).percentage(p -> p >= 30));
        Statistics.label("pressure: skipped learner later promoted").collect(stats.skippedThenPromoted)
                .coverage(c -> c.check(true).percentage(p -> p >= 3));
    }

    @Property
    void invalidIdNeverChangesTheSnapshot(@ForAll("scenarios") Scenario scenario,
            @ForAll("invalidIds") String invalidId, @ForAll boolean drop) {
        Run run = start(scenario);
        run.applyAll(scenario.actions());
        OfferingSnapshot before = run.service.getSnapshot();

        Action action = drop ? new Drop(invalidId) : new Enroll(invalidId);
        Object result = run.apply(action);

        if (drop) {
            assertEquals(DropStatus.INVALID_REQUEST, ((DropResult) result).status());
        } else {
            assertEquals(EnrollStatus.INVALID_REQUEST, ((EnrollResult) result).status());
        }
        assertEquals(before, run.service.getSnapshot(), "an invalid id changed the snapshot");
    }

    @Property
    void waitlistDropNeverChangesTheEnrolledList(@ForAll("scenarios") Scenario scenario) {
        Run run = start(scenario);
        int waitlistDrops = 0;
        for (Action action : scenario.actions()) {
            OfferingSnapshot before = run.service.getSnapshot();
            Object result = run.apply(action);
            if (result instanceof DropResult d && d.status() == DropStatus.REMOVED_FROM_WAITLIST) {
                waitlistDrops++;
                OfferingSnapshot after = run.service.getSnapshot();
                assertEquals(before.enrolledIds(), after.enrolledIds(), "a waitlist drop changed the enrolled list");
                assertTrue(d.promotedLearnerId().isEmpty(), "a waitlist drop promoted someone");
                List<String> expectedWaitlist = new ArrayList<>(before.waitlistIds());
                expectedWaitlist.remove(d.learnerId());
                assertEquals(expectedWaitlist, after.waitlistIds(), "a waitlist drop reordered the waitlist");
            }
        }
        Statistics.label("waitlist drop happened").collect(waitlistDrops > 0)
                .coverage(c -> c.check(true).percentage(p -> p >= 10)); // observed about 27%
    }

    @Property
    void enrollAfterDropOfTheSameLearnerJoinsTheTail(@ForAll("scenarios") Scenario scenario,
            @ForAll @IntRange(min = 0, max = 7) int pick, @ForAll("courseSets") Set<String> extraCourses) {
        Run run = start(scenario);
        run.applyAll(scenario.actions());
        String learnerId = scenario.learnerIds().get(pick % scenario.learnerIds().size());

        // Everyone is eligible from here on and tries to enroll, so everyone is present (enrolled or waitlisted) and
        // the waitlist is non-empty whenever there are more learners than seats. People already present keep their
        // place; the others queue after them.
        for (String id : scenario.learnerIds()) {
            run.apply(new Register(id, true, extraCourses));
            run.apply(new Enroll(id));
        }
        // The tail check proves little when the learner was already last or nobody waited: record whether someone
        // was queued behind the learner (an enrolled learner counts when the waitlist is not empty, as their drop
        // promotes the head and their return then joins behind it).
        OfferingSnapshot present = run.service.getSnapshot();
        int waitlistIndex = present.waitlistIds().indexOf(learnerId);
        boolean someoneBehind = waitlistIndex >= 0
                ? waitlistIndex < present.waitlistIds().size() - 1
                : !present.waitlistIds().isEmpty();
        run.apply(new Drop(learnerId));
        EnrollResult again = (EnrollResult) run.apply(new Enroll(learnerId));

        OfferingSnapshot after = run.service.getSnapshot();
        if (again.status() == EnrollStatus.WAITLISTED) {
            assertEquals(learnerId, after.waitlistIds().getLast(), "re-enrolled learner is not at the waitlist tail");
            assertEquals(after.waitlistIds().size(), again.waitlistPosition().orElseThrow());
        } else {
            assertEquals(EnrollStatus.ENROLLED, again.status());
            assertEquals(learnerId, after.enrolledIds().getLast(), "re-enrolled learner is not the last enrolled");
        }
        Statistics.label("re-enroll outcome").collect(again.status())
                .coverage(c -> c.check(EnrollStatus.WAITLISTED).percentage(p -> p >= 10));
        Statistics.label("someone was behind the learner before the drop").collect(someoneBehind)
                .coverage(c -> c.check(true).percentage(p -> p >= 10));
    }

    // ---- replay against store and oracle ----

    private Run start(Scenario scenario) {
        OfferingConfig config = new OfferingConfig(OFFERING_ID, scenario.capacity(), scenario.prerequisites());
        LearnerRegistry registry = newRegistry();
        CourseOfferingService service = newService(config, registry);
        ReferenceOffering reference =
                new ReferenceOffering(OFFERING_ID, scenario.capacity(), scenario.prerequisites());
        assertEquals(reference.snapshot(), service.getSnapshot(), "a new offering is not empty");
        Run run = new Run(scenario.prerequisites(), registry, service, reference);
        run.applyAll(scenario.setup());
        return run;
    }

    /** One try's store under test and its oracle, kept in step action by action. */
    private static final class Run {
        private final Set<String> prerequisites;
        private final LearnerRegistry registry;
        private final CourseOfferingService service;
        private final ReferenceOffering reference;
        private int step;

        Run(Set<String> prerequisites, LearnerRegistry registry, CourseOfferingService service,
                ReferenceOffering reference) {
            this.prerequisites = prerequisites;
            this.registry = registry;
            this.service = service;
            this.reference = reference;
        }

        void applyAll(List<Action> actions) {
            actions.forEach(this::apply);
        }

        /** Applies one action to both sides, checks result, snapshot and invariants; returns the store's result. */
        Object apply(Action action) {
            step++;
            String where = "step " + step + " " + action;
            Object result = switch (action) {
                case Register r -> {
                    Set<String> courses = r.courses(prerequisites);
                    registry.registerLearner(r.learnerId(), courses);
                    reference.registerLearner(r.learnerId(), courses);
                    yield null;
                }
                case UpdateCourses u -> {
                    Set<String> courses = u.courses(prerequisites);
                    if (reference.isRegistered(u.learnerId())) {
                        registry.updateCompletedCourses(u.learnerId(), courses);
                        reference.updateCompletedCourses(u.learnerId(), courses);
                    } else {
                        assertThrows(IllegalArgumentException.class,
                                () -> registry.updateCompletedCourses(u.learnerId(), courses), where);
                    }
                    yield null;
                }
                case Remove r -> {
                    assertEquals(reference.removeLearner(r.learnerId()), registry.removeLearner(r.learnerId()), where);
                    yield null;
                }
                case Enroll e -> {
                    EnrollResult actual = service.enroll(e.learnerId());
                    assertSameEnroll(reference.enroll(e.learnerId()), actual, where);
                    yield actual;
                }
                case Drop d -> {
                    DropResult actual = service.drop(d.learnerId());
                    assertSameDrop(reference.drop(d.learnerId()), actual, where);
                    yield actual;
                }
            };
            OfferingSnapshot snapshot = service.getSnapshot();
            assertEquals(reference.snapshot(), snapshot, where);
            SHARED_SUITE.assertInvariants(snapshot);
            return result;
        }

        /** Compares the domain outcome; the free-text reason is not part of the policy. */
        private static void assertSameEnroll(EnrollResult expected, EnrollResult actual, String where) {
            assertEquals(expected.status(), actual.status(), where);
            assertEquals(expected.learnerId(), actual.learnerId(), where);
            assertEquals(expected.waitlistPosition(), actual.waitlistPosition(), where);
            assertEquals(expected.missingPrerequisites(), actual.missingPrerequisites(), where);
        }

        private static void assertSameDrop(DropResult expected, DropResult actual, String where) {
            assertEquals(expected.status(), actual.status(), where);
            assertEquals(expected.learnerId(), actual.learnerId(), where);
            assertEquals(expected.promotedLearnerId(), actual.promotedLearnerId(), where);
            assertEquals(expected.skippedLearnerIds(), actual.skippedLearnerIds(), where);
        }
    }

    // ---- generators ----

    @Provide
    Arbitrary<Scenario> scenarios() {
        Arbitrary<Integer> capacity = Arbitraries.integers().between(1, 4);
        // With no prerequisites every registered learner is always eligible and nobody can be skipped, so that case
        // keeps a small share (1 in 8) while the rest of the scenarios have one or two.
        Arbitrary<Set<String>> prerequisites = Arbitraries.frequencyOf(
                Tuple.of(7, nonEmptyPrerequisites()), Tuple.of(1, Arbitraries.just(Set.<String>of())));
        Arbitrary<Integer> learnerCount = Arbitraries.integers().between(3, MAX_LEARNERS);
        // Actions draw from all MAX_LEARNERS ids and are folded onto the first learnerCount afterwards. A flatMap
        // over learnerCount would build a fresh list generator per value, which mostly yields very short lists.
        // Sizes are uniform over 1..60 without edge-case injection; both jqwik defaults favour one-element lists.
        Arbitrary<List<Action>> actions = actions(idPool(MAX_LEARNERS)).list().ofMinSize(1).ofMaxSize(60)
                .withSizeDistribution(RandomDistribution.uniform()).withoutEdgeCases();
        // Most learners start registered and eligible, so offerings fill and waitlists form within a short sequence.
        Arbitrary<List<Start>> starts = Arbitraries.frequency(
                Tuple.of(6, Start.ELIGIBLE), Tuple.of(2, Start.INELIGIBLE), Tuple.of(1, Start.UNREGISTERED))
                .list().ofSize(MAX_LEARNERS);
        return Combinators.combine(capacity, prerequisites, learnerCount, starts, actions).as(Scenario::of);
    }

    private static Arbitrary<Set<String>> nonEmptyPrerequisites() {
        return Arbitraries.of(COURSES).set().ofMinSize(1).ofMaxSize(2);
    }

    /**
     * Skip-and-retain under pressure: capacity 1 to 3 plus two to four queued learners, then 8 to 24 steps weighted
     * towards revoking the head of the waitlist, re-granting the head of the waitlist and dropping enrolled ones.
     */
    @Provide
    Arbitrary<PressureScenario> pressureScenarios() {
        Arbitrary<Integer> capacity = Arbitraries.integers().between(1, 3);
        Arbitrary<Integer> waiting = Arbitraries.integers().between(2, 4);
        Arbitrary<Step> step = Combinators.combine(
                Arbitraries.frequency(
                        Tuple.of(4, StepKind.REVOKE_HEAD), Tuple.of(2, StepKind.REVOKE_WAITLISTED),
                        Tuple.of(3, StepKind.REGRANT_HEAD), Tuple.of(1, StepKind.REGRANT_WAITLISTED),
                        Tuple.of(6, StepKind.DROP_ENROLLED),
                        Tuple.of(1, StepKind.DROP_WAITLISTED), Tuple.of(2, StepKind.ENROLL_ANY)),
                Arbitraries.integers().between(0, 11)).as(Step::new);
        Arbitrary<List<Step>> steps = step.list().ofMinSize(8).ofMaxSize(24)
                .withSizeDistribution(RandomDistribution.uniform()).withoutEdgeCases();
        return Combinators.combine(capacity, nonEmptyPrerequisites(), waiting, steps).as(PressureScenario::new);
    }

    /** What the drops of one try showed, for the generator-health labels. */
    private static final class DropStats {
        private boolean promoted;
        private boolean skipped;
        private boolean skippedThenPromoted;
        private final Set<String> retained = new HashSet<>();

        void record(DropResult d) {
            if (d.status() != DropStatus.DROPPED) {
                return;
            }
            d.promotedLearnerId().ifPresent(id -> {
                promoted = true;
                skippedThenPromoted |= retained.remove(id);
            });
            skipped |= !d.skippedLearnerIds().isEmpty();
            retained.addAll(d.skippedLearnerIds());
        }
    }

    /** A learner's directory entry before the action sequence starts. */
    enum Start { ELIGIBLE, INELIGIBLE, UNREGISTERED }

    private static List<String> idPool(int count) {
        return IntStream.rangeClosed(1, count).mapToObj(i -> "s" + i).toList();
    }

    @Provide
    Arbitrary<String> invalidIds() {
        return Arbitraries.of(INVALID_IDS).injectNull(0.2);
    }

    @Provide
    Arbitrary<Set<String>> courseSets() {
        return Arbitraries.of(COURSES).set();
    }

    /**
     * Weighted so that offerings fill, waitlists form and promotions happen: most registrations grant the
     * prerequisites, enroll is the most common action, and course updates revoke eligibility half the time so
     * skip-and-retain is reached (rarely; the pressure property aims at it).
     */
    private Arbitrary<Action> actions(List<String> ids) {
        Arbitrary<String> id = Arbitraries.of(ids);
        Arbitrary<String> anyId = Arbitraries.frequencyOf(Tuple.of(12, id), Tuple.of(1, invalidIds()));
        Arbitrary<Boolean> mostlyGrant = Arbitraries.frequency(Tuple.of(3, true), Tuple.of(1, false));
        Arbitrary<Boolean> grant = Arbitraries.of(true, false);
        return Arbitraries.frequencyOf(
                Tuple.of(2, Combinators.combine(id, mostlyGrant, courseSets()).as(Register::new)),
                Tuple.of(4, Combinators.combine(id, grant, courseSets()).as(UpdateCourses::new)),
                Tuple.of(1, id.map(Remove::new)),
                Tuple.of(10, anyId.map(Enroll::new)),
                Tuple.of(4, anyId.map(Drop::new)));
    }

    // ---- generated values (records, so a shrunk counterexample prints readably) ----

    /**
     * One generated try: the offering definition, the learner ids, their initial registrations ({@code setup},
     * register actions only) and the action sequence.
     */
    record Scenario(int capacity, Set<String> prerequisites, List<String> learnerIds, List<Action> setup,
            List<Action> actions) {
        /** Folds pool ids s1..s8 onto s1..s{learnerCount}; invalid ids are kept as they are. */
        static Scenario of(int capacity, Set<String> prerequisites, int learnerCount, List<Start> starts,
                List<Action> actions) {
            List<String> pool = idPool(MAX_LEARNERS);
            List<String> ids = idPool(learnerCount);
            List<Action> setup = new ArrayList<>();
            for (int i = 0; i < learnerCount; i++) {
                if (starts.get(i) != Start.UNREGISTERED) {
                    setup.add(new Register(ids.get(i), starts.get(i) == Start.ELIGIBLE, Set.of()));
                }
            }
            List<Action> folded = actions.stream().map(a -> {
                int index = pool.indexOf(a.learnerId());
                return index < 0 ? a : a.withLearnerId(ids.get(index % learnerCount));
            }).toList();
            return new Scenario(capacity, prerequisites, ids, List.copyOf(setup), folded);
        }

    }

    /**
     * A try of the pressure property: {@code capacity + waiting} learners, all registered eligible and enrolled in
     * order, so the first {@code capacity} hold seats and the others queue; then steps that are resolved against
     * the live snapshot (so a revoke always hits a waitlisted learner when one exists).
     */
    record PressureScenario(int capacity, Set<String> prerequisites, int waiting, List<Step> steps) {
        List<String> learnerIds() {
            return idPool(capacity + waiting);
        }

        /** The offering filled to capacity with {@code waiting} learners queued; {@code actions} is empty. */
        Scenario opening() {
            List<String> ids = learnerIds();
            List<Action> setup = new ArrayList<>();
            ids.forEach(id -> setup.add(new Register(id, true, Set.of())));
            ids.forEach(id -> setup.add(new Enroll(id)));
            return new Scenario(capacity, prerequisites, ids, List.copyOf(setup), List.of());
        }
    }

    enum StepKind {
        REVOKE_HEAD, REVOKE_WAITLISTED, REGRANT_HEAD, REGRANT_WAITLISTED, DROP_ENROLLED, DROP_WAITLISTED, ENROLL_ANY
    }

    /** One pressure step: what to do and which of the candidates to do it to (taken modulo their number). */
    record Step(StepKind kind, int pick) {
        /** The concrete action against the current state, or empty when no learner qualifies. */
        Optional<Action> resolve(OfferingSnapshot snapshot, List<String> allIds) {
            return switch (kind) {
                // a revoke grants no courses, so the learner is surely ineligible afterwards
                case REVOKE_HEAD -> choose(snapshot.waitlistIds(), 0).map(id -> new UpdateCourses(id, false, Set.of()));
                case REVOKE_WAITLISTED -> choose(snapshot.waitlistIds(), pick)
                        .map(id -> new UpdateCourses(id, false, Set.of()));
                case REGRANT_HEAD -> choose(snapshot.waitlistIds(), 0).map(id -> new UpdateCourses(id, true, Set.of()));
                case REGRANT_WAITLISTED -> choose(snapshot.waitlistIds(), pick)
                        .map(id -> new UpdateCourses(id, true, Set.of()));
                case DROP_ENROLLED -> choose(snapshot.enrolledIds(), pick).map(Drop::new);
                case DROP_WAITLISTED -> choose(snapshot.waitlistIds(), pick).map(Drop::new);
                case ENROLL_ANY -> choose(allIds, pick).map(Enroll::new);
            };
        }

        private static Optional<String> choose(List<String> candidates, int index) {
            return candidates.isEmpty() ? Optional.empty() : Optional.of(candidates.get(index % candidates.size()));
        }
    }

    sealed interface Action permits Register, UpdateCourses, Remove, Enroll, Drop {
        String learnerId();

        Action withLearnerId(String learnerId);
    }

    /** Registers or replaces a learner; {@code grantPrerequisites} adds the offering's prerequisites. */
    record Register(String learnerId, boolean grantPrerequisites, Set<String> extraCourses) implements Action {
        Set<String> courses(Set<String> prerequisites) {
            return withPrerequisites(grantPrerequisites, extraCourses, prerequisites);
        }

        @Override
        public Register withLearnerId(String id) {
            return new Register(id, grantPrerequisites, extraCourses);
        }
    }

    /** Replaces an existing learner's completed courses (unregistered: the store must refuse and change nothing). */
    record UpdateCourses(String learnerId, boolean grantPrerequisites, Set<String> extraCourses) implements Action {
        Set<String> courses(Set<String> prerequisites) {
            return withPrerequisites(grantPrerequisites, extraCourses, prerequisites);
        }

        @Override
        public UpdateCourses withLearnerId(String id) {
            return new UpdateCourses(id, grantPrerequisites, extraCourses);
        }
    }

    record Remove(String learnerId) implements Action {
        @Override
        public Remove withLearnerId(String id) {
            return new Remove(id);
        }
    }

    record Enroll(String learnerId) implements Action {
        @Override
        public Enroll withLearnerId(String id) {
            return new Enroll(id);
        }
    }

    record Drop(String learnerId) implements Action {
        @Override
        public Drop withLearnerId(String id) {
            return new Drop(id);
        }
    }

    private static Set<String> withPrerequisites(boolean grant, Set<String> extra, Set<String> prerequisites) {
        Set<String> courses = new HashSet<>(extra);
        if (grant) {
            courses.addAll(prerequisites);
        }
        return courses;
    }
}
