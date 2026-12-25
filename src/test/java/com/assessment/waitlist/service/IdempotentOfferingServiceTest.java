package com.assessment.waitlist.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.assessment.waitlist.api.IdempotentOfferingService;
import com.assessment.waitlist.api.LearnerRegistry;
import com.assessment.waitlist.model.DropResult;
import com.assessment.waitlist.model.EnrollResult;
import com.assessment.waitlist.model.IdempotencyContext;
import com.assessment.waitlist.model.IdempotentOutcome;
import com.assessment.waitlist.model.StoredResponse;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** Idempotency-Key behaviour (H2-07) shared by every store. */
public abstract class IdempotentOfferingServiceTest {
    protected static final String PREREQ = "CS101";

    protected LearnerRegistry directory;
    protected IdempotentOfferingService service;

    protected abstract LearnerRegistry createRegistry();

    /** An offering with capacity 1 over {@link #directory}, with no stored responses. */
    protected abstract IdempotentOfferingService createService();

    /** Makes every response stored so far older than the retention period. */
    protected abstract void expireStoredResponses();

    @BeforeEach
    void setUp() {
        directory = createRegistry();
        service = createService();
        for (String id : new String[] {"a", "b"}) {
            directory.registerLearner(id, Set.of(PREREQ));
        }
    }

    protected static IdempotencyContext context(String subject, String operation, String learnerId, String key) {
        return IdempotencyContext.of(subject, operation, learnerId, key, "request-1");
    }

    protected static StoredResponse encode(EnrollResult r) {
        return new StoredResponse(201, r.status() + ":" + r.learnerId() + ":" + r.waitlistPosition());
    }

    protected static StoredResponse encode(DropResult r) {
        return new StoredResponse(200, r.status() + ":" + r.learnerId() + ":" + r.promotedLearnerId());
    }

    private IdempotentOutcome<EnrollResult> enroll(String id, String key) {
        return service.enroll(id, context(id, "ENROLL", id, key), IdempotentOfferingServiceTest::encode);
    }

    private IdempotentOutcome<DropResult> drop(String id, String key) {
        return service.drop(id, context(id, "DROP", id, key), IdempotentOfferingServiceTest::encode);
    }

    private static <R> StoredResponse executed(IdempotentOutcome<R> outcome) {
        return assertInstanceOf(IdempotentOutcome.Executed.class, outcome).response();
    }

    private static <R> StoredResponse replayed(IdempotentOutcome<R> outcome) {
        return assertInstanceOf(IdempotentOutcome.Replayed.class, outcome).response();
    }

    @Test
    void aRetryReplaysTheStoredResponseAndRunsNothing() {
        StoredResponse first = executed(enroll("a", "k1"));

        assertEquals(first, replayed(enroll("a", "k1")));
        assertEquals(List.of("a"), service.getSnapshot().enrolledIds());
        assertEquals(List.of(), service.getSnapshot().waitlistIds());
    }

    @Test
    void aStaleEnrollRetryAfterADropDoesNotEnrollAgain() {
        StoredResponse first = executed(enroll("a", "k1"));
        service.drop("a");

        assertEquals(first, replayed(enroll("a", "k1")));
        assertEquals(List.of(), service.getSnapshot().enrolledIds());
    }

    @Test
    void aStaleDropRetryDoesNotDropAgainAndPromotesNobody() {
        service.enroll("a");
        StoredResponse first = executed(drop("a", "k1"));
        service.enroll("a");
        service.enroll("b");

        assertEquals(first, replayed(drop("a", "k1")));
        assertEquals(List.of("a"), service.getSnapshot().enrolledIds());
        assertEquals(List.of("b"), service.getSnapshot().waitlistIds());
    }

    @Test
    void theSameScopeWithAnotherRequestIsRefusedAndChangesNothing() {
        executed(enroll("a", "k1"));
        service.drop("a");
        IdempotencyContext other = IdempotencyContext.of("a", "ENROLL", "a", "k1", "request-2");

        assertInstanceOf(IdempotentOutcome.KeyReused.class,
                service.enroll("a", other, IdempotentOfferingServiceTest::encode));
        assertEquals(List.of(), service.getSnapshot().enrolledIds());
    }

    @Test
    void unsuccessfulDomainOutcomesAreReplayedToo() {
        StoredResponse notFound = executed(enroll("late", "k1"));
        directory.registerLearner("late", Set.of(PREREQ));

        assertEquals(notFound, replayed(enroll("late", "k1")));
        assertEquals(List.of(), service.getSnapshot().enrolledIds());
    }

    @Test
    void anotherSubjectOperationLearnerOrKeyIsAnotherScope() {
        executed(enroll("a", "k1"));

        executed(service.enroll("a", context("registrar", "ENROLL", "a", "k1"),
                IdempotentOfferingServiceTest::encode));
        executed(enroll("b", "k1"));
        executed(enroll("a", "k2"));
        executed(drop("a", "k1"));
    }

    @Test
    void anExpiredResponseIsForgottenAndTheNewOneIsStored() {
        executed(enroll("a", "k1"));
        service.drop("a");
        expireStoredResponses();

        StoredResponse again = executed(enroll("a", "k1"));

        assertEquals(List.of("a"), service.getSnapshot().enrolledIds());
        assertEquals(again, replayed(enroll("a", "k1")));
    }

    @Test
    void anInvalidIdIsAnsweredWithoutBeingStored() {
        executed(enroll(" a ", "k1"));
        executed(enroll(" a ", "k1"));
        executed(drop(" a ", "k1"));
        executed(drop(" a ", "k1"));
        for (String bad : new String[] {"a\nb", "\u00A0a"}) {
            executed(enroll(bad, "k2"));
            executed(enroll(bad, "k2"));
            executed(drop(bad, "k3"));
            executed(drop(bad, "k3"));
        }
        assertEquals(List.of(), service.getSnapshot().enrolledIds());
    }

    @Test
    void concurrentRequestsWithOneKeyRunOnceAndAllGetThatResponse() throws Exception {
        assertRacingDropsRunOnce(List.of(service));
    }

    /**
     * Sixteen threads send one drop request, spread over {@code instances}: a second execution would drop nobody and
     * answer NOT_ENROLLED, so the responses would differ.
     */
    protected void assertRacingDropsRunOnce(List<IdempotentOfferingService> instances) throws Exception {
        for (int round = 0; round < 10; round++) {
            String key = "race-" + round;
            service.enroll("a");
            service.enroll("b");
            List<Callable<IdempotentOutcome<DropResult>>> tasks = new ArrayList<>();
            for (int i = 0; i < 16; i++) {
                IdempotentOfferingService instance = instances.get(i % instances.size());
                tasks.add(() -> instance.drop("a", context("a", "DROP", "a", key),
                        IdempotentOfferingServiceTest::encode));
            }
            List<StoredResponse> responses = new ArrayList<>();
            int executions = 0;
            try (ExecutorService pool = Executors.newFixedThreadPool(16)) {
                for (Future<IdempotentOutcome<DropResult>> f : pool.invokeAll(tasks)) {
                    switch (f.get()) {
                        case IdempotentOutcome.Executed<DropResult> e -> {
                            executions++;
                            responses.add(e.response());
                        }
                        case IdempotentOutcome.Replayed<DropResult> r -> responses.add(r.response());
                        case IdempotentOutcome.KeyReused<DropResult> k -> throw new AssertionError("key reused");
                    }
                }
            }
            assertEquals(1, executions, "executions in round " + round);
            assertEquals(16, responses.size());
            assertTrue(responses.stream().distinct().count() == 1, "one response: " + responses);
            assertEquals(List.of("b"), service.getSnapshot().enrolledIds());
            service.drop("b");
        }
    }
}
