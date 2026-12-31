package com.assessment.waitlist.persistence;

import com.assessment.waitlist.api.IdempotentOfferingService;
import com.assessment.waitlist.api.StoreReadiness;
import com.assessment.waitlist.model.CapacityResult;
import com.assessment.waitlist.model.CapacityStatus;
import com.assessment.waitlist.model.DropResult;
import com.assessment.waitlist.model.DropStatus;
import com.assessment.waitlist.model.EnrollResult;
import com.assessment.waitlist.model.EnrollStatus;
import com.assessment.waitlist.model.IdempotencyContext;
import com.assessment.waitlist.model.IdempotentOutcome;
import com.assessment.waitlist.model.LearnerIds;
import com.assessment.waitlist.model.Learner;
import com.assessment.waitlist.model.OfferingConfig;
import com.assessment.waitlist.model.OfferingSnapshot;
import com.assessment.waitlist.model.OfferingSummary;
import com.assessment.waitlist.model.PromotionResult;
import com.assessment.waitlist.model.StoredResponse;
import com.assessment.waitlist.model.RegistrationState;
import com.assessment.waitlist.model.RegistrationStatus;
import com.assessment.waitlist.model.WaitlistPage;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Function;
import javax.sql.DataSource;

/**
 * PostgreSQL implementation of the offering service. Every operation is one transaction that first takes
 * {@code SELECT ... FOR UPDATE} on the offering row, serializing writers per offering across all nodes
 * (the distributed equivalent of the in-memory ReentrantLock). Uniqueness and enrolled/waitlisted
 * disjointness are enforced by the (offering_id, learner_id) primary key on a single registrations table.
 *
 * The capacity lives in the offering row. The configured capacity only seeds a new row; after that,
 * {@link #changeCapacity(int)} is the only way to change it, and every operation reads it under the row lock.
 *
 * Policy is identical to the in-memory service. One difference: a database error while evaluating a
 * waitlisted candidate aborts the whole drop (rolled back, seat not lost) instead of skipping the candidate.
 */
public final class PostgresCourseOfferingService implements IdempotentOfferingService, StoreReadiness {
    /** Expired stored responses deleted per keyed request: bounded work under the offering lock. */
    private static final int PURGE_BATCH = 100;
    private static final Duration READINESS_TIMEOUT = Duration.ofSeconds(2);
    /** Probes run here so the 2 s bound also covers waiting for a pooled connection (Hikari waits up to 10 s). */
    private static final ExecutorService PROBES = Executors.newVirtualThreadPerTaskExecutor();
    private static final System.Logger LOG = System.getLogger(PostgresCourseOfferingService.class.getName());

    private final DataSource ds;
    private final OfferingConfig config;
    private final PostgresLearnerDirectory learners;

    public PostgresCourseOfferingService(DataSource ds, OfferingConfig config, PostgresLearnerDirectory learners) {
        this.ds = Objects.requireNonNull(ds);
        this.config = Objects.requireNonNull(config);
        this.learners = Objects.requireNonNull(learners);
        ensureOffering();
    }

    @Override
    public EnrollResult enroll(String learnerId) {
        if (!LearnerIds.isValid(learnerId)) {
            return new EnrollResult(EnrollStatus.INVALID_REQUEST, learnerId, Optional.empty(), Set.of(),
                    LearnerIds.RULE);
        }
        return inTransaction("enroll", c -> doEnroll(c, learnerId));
    }

    @Override
    public DropResult drop(String learnerId) {
        if (!LearnerIds.isValid(learnerId)) {
            return new DropResult(DropStatus.INVALID_REQUEST, learnerId, Optional.empty(), List.of(),
                    LearnerIds.RULE);
        }
        return inTransaction("drop", c -> doDrop(c, learnerId));
    }

    @Override
    public IdempotentOutcome<EnrollResult> enroll(String learnerId, IdempotencyContext context,
                                                  Function<EnrollResult, StoredResponse> encoder) {
        Objects.requireNonNull(context);
        Objects.requireNonNull(encoder);
        if (!LearnerIds.isValid(learnerId)) {
            EnrollResult invalid = enroll(learnerId);
            return new IdempotentOutcome.Executed<>(invalid, encoder.apply(invalid));
        }
        return inTransaction("enroll", c -> once(c, context, x -> doEnroll(x, learnerId), encoder));
    }

    @Override
    public IdempotentOutcome<DropResult> drop(String learnerId, IdempotencyContext context,
                                              Function<DropResult, StoredResponse> encoder) {
        Objects.requireNonNull(context);
        Objects.requireNonNull(encoder);
        if (!LearnerIds.isValid(learnerId)) {
            DropResult invalid = drop(learnerId);
            return new IdempotentOutcome.Executed<>(invalid, encoder.apply(invalid));
        }
        return inTransaction("drop", c -> once(c, context, x -> doDrop(x, learnerId), encoder));
    }

    @Override
    public OfferingSnapshot getSnapshot() {
        return inTransaction("getSnapshot", c -> {
            List<String> enrolled = ids(c, "ENROLLED", "enrolled_seq");
            List<String> waitlist = ids(c, "WAITLISTED", "queue_seq");
            int capacity = storedCapacity(c);
            return new OfferingSnapshot(config.offeringId(), capacity, enrolled, waitlist,
                    capacity - enrolled.size());
        });
    }

    /**
     * Keyset page on {@code queue_seq} (H2-01): one indexed range read on {@code idx_registrations_queue
     * (offering_id, state, queue_seq)} that stops after {@code limit + 1} rows (the extra row says whether another
     * page follows). No OFFSET, so the cost does not grow with the depth of the cursor. Runs under the offering row
     * lock like every operation, so the page never sees a drop or promotion half done.
     */
    @Override
    public WaitlistPage getWaitlistPage(long after, int limit) {
        if (!WaitlistPage.isValidRequest(after, limit)) {
            return WaitlistPage.invalidRequest();
        }
        return inTransaction("getWaitlistPage", c -> waitlistPage(c, after, limit));
    }

    @Override
    public OfferingSummary getSummary() {
        return inTransaction("getSummary", c -> new OfferingSummary(config.offeringId(), storedCapacity(c),
                count(c, "ENROLLED"), count(c, "WAITLISTED")));
    }

    /**
     * At most two indexed reads on one connection, under the offering row lock like every operation, so the state and
     * the position come from the same moment.
     */
    @Override
    public RegistrationStatus statusOf(String learnerId) {
        if (!LearnerIds.isValid(learnerId)) {
            return new RegistrationStatus(learnerId, RegistrationState.INVALID_REQUEST, Optional.empty());
        }
        return inTransaction("statusOf", c -> {
            Optional<String> state = stateOf(c, learnerId);
            if (state.isEmpty()) {
                return new RegistrationStatus(learnerId, RegistrationState.NOT_PRESENT, Optional.empty());
            }
            if (state.get().equals("ENROLLED")) {
                return new RegistrationStatus(learnerId, RegistrationState.ENROLLED, Optional.empty());
            }
            return new RegistrationStatus(learnerId, RegistrationState.WAITLISTED,
                    Optional.of(waitlistPosition(c, learnerId)));
        });
    }

    /** Runs {@code SELECT 1} with a 2 s overall bound. Any failure or timeout is "not ready"; the cause is not exposed. */
    @Override
    public boolean isReady() {
        return isReady(READINESS_TIMEOUT);
    }

    boolean isReady(Duration timeout) {
        Future<Boolean> probe = PROBES.submit(this::probe);
        try {
            return probe.get(timeout.toNanos(), TimeUnit.NANOSECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            probe.cancel(true);
            return false;
        } catch (TimeoutException | ExecutionException e) {
            probe.cancel(true);
            return false;
        }
    }

    private boolean probe() {
        try (Connection c = ds.getConnection(); Statement st = c.createStatement()) {
            st.setQueryTimeout((int) READINESS_TIMEOUT.toSeconds());
            try (ResultSet rs = st.executeQuery("SELECT 1")) {
                return rs.next() && rs.getInt(1) == 1;
            }
        } catch (SQLException e) {
            return false;
        }
    }

    // ---- operations (run inside a transaction holding the offering row lock) ----

    private EnrollResult doEnroll(Connection c, String id) throws SQLException {
        Optional<String> state = stateOf(c, id);
        if (state.isPresent()) {
            if (state.get().equals("ENROLLED")) {
                return new EnrollResult(EnrollStatus.ALREADY_ENROLLED, id, Optional.empty(), Set.of(),
                        "Learner is already enrolled.");
            }
            return new EnrollResult(EnrollStatus.ALREADY_WAITLISTED, id, Optional.of(waitlistPosition(c, id)),
                    Set.of(), "Learner is already on the waitlist.");
        }
        Optional<Learner> learner = learners.find(c, id);
        if (learner.isEmpty()) {
            return new EnrollResult(EnrollStatus.LEARNER_NOT_FOUND, id, Optional.empty(), Set.of(),
                    "Learner is not registered.");
        }
        Set<String> missing = new TreeSet<>(config.prerequisites());
        missing.removeAll(learner.get().completedCourses());
        if (!missing.isEmpty()) {
            return new EnrollResult(EnrollStatus.PREREQUISITE_NOT_MET, id, Optional.empty(), missing,
                    "Missing prerequisites: " + missing);
        }
        if (count(c, "ENROLLED") < storedCapacity(c)) {
            update(c, "INSERT INTO registrations (offering_id, learner_id, state, enrolled_seq) "
                    + "VALUES (?, ?, 'ENROLLED', nextval('registration_seq'))", config.offeringId(), id);
            return new EnrollResult(EnrollStatus.ENROLLED, id, Optional.empty(), Set.of(), "Enrolled.");
        }
        update(c, "INSERT INTO registrations (offering_id, learner_id, state) VALUES (?, ?, 'WAITLISTED')",
                config.offeringId(), id);
        return new EnrollResult(EnrollStatus.WAITLISTED, id, Optional.of(waitlistPosition(c, id)), Set.of(),
                "Offering is full; added to waitlist.");
    }

    private DropResult doDrop(Connection c, String id) throws SQLException {
        if (update(c, "DELETE FROM registrations WHERE offering_id = ? AND learner_id = ? AND state = 'ENROLLED'",
                config.offeringId(), id) == 1) {
            return promote(c, id);
        }
        if (update(c, "DELETE FROM registrations WHERE offering_id = ? AND learner_id = ? AND state = 'WAITLISTED'",
                config.offeringId(), id) == 1) {
            return new DropResult(DropStatus.REMOVED_FROM_WAITLIST, id, Optional.empty(), List.of(),
                    "Removed from waitlist; no seat opened.");
        }
        return new DropResult(DropStatus.NOT_ENROLLED, id, Optional.empty(), List.of(),
                "Learner is neither enrolled nor waitlisted.");
    }

    /** Scans the waitlist in queue order; first live-eligible learner is promoted, ineligible ones are left in place. */
    private DropResult promote(Connection c, String droppedId) throws SQLException {
        List<String> skipped = new ArrayList<>();
        String promoted = null;
        String sql = "SELECT r.learner_id, l.completed_courses FROM registrations r "
                + "LEFT JOIN learners l ON l.learner_id = r.learner_id "
                + "WHERE r.offering_id = ? AND r.state = 'WAITLISTED' ORDER BY r.queue_seq";
        try (PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setString(1, config.offeringId());
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    String candidate = rs.getString(1);
                    java.sql.Array completedArray = rs.getArray(2); // null when the learner row no longer exists
                    boolean eligible = completedArray != null
                            && PostgresLearnerDirectory.toSet(completedArray).containsAll(config.prerequisites());
                    if (eligible) {
                        promoted = candidate;
                        break;
                    }
                    skipped.add(candidate);
                }
            }
        }
        if (promoted != null) {
            update(c, "UPDATE registrations SET state = 'ENROLLED', enrolled_seq = nextval('registration_seq'), "
                    + "updated_at = now() "
                    + "WHERE offering_id = ? AND learner_id = ?", config.offeringId(), promoted);
        }
        String reason = promoted != null
                ? "Dropped; promoted " + promoted + "."
                : "Dropped; no eligible waitlisted learner to promote.";
        return new DropResult(DropStatus.DROPPED, droppedId, Optional.ofNullable(promoted), skipped, reason);
    }

    @Override
    public PromotionResult fillOpenSeats() {
        return inTransaction("fillOpenSeats", this::fill);
    }

    @Override
    public CapacityResult changeCapacity(int newCapacity) {
        if (!CapacityResult.isValidCapacity(newCapacity)) {
            return new CapacityResult(CapacityStatus.INVALID_REQUEST, 0, List.of(), List.of(),
                    CapacityResult.RANGE_RULE);
        }
        return inTransaction("changeCapacity", c -> {
            int current = storedCapacity(c);
            if (newCapacity == current) {
                return new CapacityResult(CapacityStatus.UNCHANGED, current, List.of(), List.of(),
                        "Capacity is already " + current + ".");
            }
            int enrolled = count(c, "ENROLLED");
            if (newCapacity < enrolled) {
                return new CapacityResult(CapacityStatus.BELOW_ENROLLED, current, List.of(), List.of(),
                        "Capacity cannot be less than the " + enrolled + " enrolled learners.");
            }
            try (PreparedStatement ps = c.prepareStatement(
                    "UPDATE offerings SET capacity = ?, updated_at = now() WHERE offering_id = ?")) {
                ps.setInt(1, newCapacity);
                ps.setString(2, config.offeringId());
                ps.executeUpdate();
            }
            PromotionResult filled = fill(c);
            return new CapacityResult(CapacityStatus.CHANGED, newCapacity, filled.promotedLearnerIds(),
                    filled.skippedLearnerIds(), "Capacity set to " + newCapacity + "; promoted "
                    + filled.promotedLearnerIds().size() + ".");
        });
    }

    /**
     * Promotes eligible waitlisted learners in queue order until no seat is open or the waitlist ends. Ineligible
     * learners (missing prerequisites, or no learner row) are skipped and keep their place. Caller holds the row lock.
     */
    private PromotionResult fill(Connection c) throws SQLException {
        int open = storedCapacity(c) - count(c, "ENROLLED");
        List<String> promoted = new ArrayList<>();
        List<String> skipped = new ArrayList<>();
        if (open > 0) {
            String sql = "SELECT r.learner_id, l.completed_courses FROM registrations r "
                    + "LEFT JOIN learners l ON l.learner_id = r.learner_id "
                    + "WHERE r.offering_id = ? AND r.state = 'WAITLISTED' ORDER BY r.queue_seq";
            try (PreparedStatement ps = c.prepareStatement(sql)) {
                ps.setString(1, config.offeringId());
                try (ResultSet rs = ps.executeQuery()) {
                    while (promoted.size() < open && rs.next()) {
                        String candidate = rs.getString(1);
                        java.sql.Array completedArray = rs.getArray(2);
                        boolean eligible = completedArray != null
                                && PostgresLearnerDirectory.toSet(completedArray).containsAll(config.prerequisites());
                        if (eligible) {
                            promoted.add(candidate);
                        } else {
                            skipped.add(candidate);
                        }
                    }
                }
            }
            for (String id : promoted) {
                update(c, "UPDATE registrations SET state = 'ENROLLED', enrolled_seq = nextval('registration_seq'), "
                        + "updated_at = now() WHERE offering_id = ? AND learner_id = ?", config.offeringId(), id);
            }
        }
        return new PromotionResult(promoted, skipped, Math.max(0, open - promoted.size()));
    }

    // ---- idempotency (same transaction and connection as the operation, after the offering row lock) ----

    /**
     * Replays a live stored response, or runs the operation and stores its response; both commit together. The
     * offering row lock is already held, so a concurrent request with the same scope waits here and then, in READ
     * COMMITTED, sees the committed row.
     */
    private <R> IdempotentOutcome<R> once(Connection c, IdempotencyContext context, TxWork<R> operation,
                                          Function<R, StoredResponse> encoder) throws SQLException {
        purgeExpired(c);
        try (PreparedStatement ps = c.prepareStatement(
                "SELECT request_hash, status, body FROM idempotency_keys WHERE offering_id = ? AND scope_hash = ? "
                        + "AND created_at > now() - make_interval(secs => ?)")) {
            ps.setString(1, config.offeringId());
            ps.setString(2, context.scopeHash());
            ps.setDouble(3, RETENTION.toSeconds());
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    return rs.getString(1).equals(context.requestHash())
                            ? new IdempotentOutcome.Replayed<>(new StoredResponse(rs.getInt(2), rs.getString(3)))
                            : new IdempotentOutcome.KeyReused<>();
                }
            }
        }
        R result = operation.run(c);
        StoredResponse response = encoder.apply(result);
        // An expired row of this scope may still be there: replace it.
        try (PreparedStatement ps = c.prepareStatement(
                "INSERT INTO idempotency_keys (offering_id, scope_hash, request_hash, status, body) "
                        + "VALUES (?, ?, ?, ?, ?) ON CONFLICT (offering_id, scope_hash) DO UPDATE SET "
                        + "request_hash = excluded.request_hash, status = excluded.status, body = excluded.body, "
                        + "created_at = now(), updated_at = now()")) {
            ps.setString(1, config.offeringId());
            ps.setString(2, context.scopeHash());
            ps.setString(3, context.requestHash());
            ps.setInt(4, response.status());
            ps.setString(5, response.body());
            ps.executeUpdate();
        }
        return new IdempotentOutcome.Executed<>(result, response);
    }

    private void purgeExpired(Connection c) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(
                "DELETE FROM idempotency_keys WHERE offering_id = ? AND scope_hash IN (SELECT scope_hash "
                        + "FROM idempotency_keys WHERE offering_id = ? AND created_at <= now() - make_interval(secs => ?) "
                        + "ORDER BY created_at LIMIT ?)")) {
            ps.setString(1, config.offeringId());
            ps.setString(2, config.offeringId());
            ps.setDouble(3, RETENTION.toSeconds());
            ps.setInt(4, PURGE_BATCH);
            ps.executeUpdate();
        }
    }

    // ---- helpers ----

    @FunctionalInterface
    private interface TxWork<T> {
        T run(Connection c) throws SQLException;
    }

    private <T> T inTransaction(String name, TxWork<T> work) {
        try (Connection c = ds.getConnection()) {
            c.setAutoCommit(false);
            try {
                lockOffering(c);
                T result = work.run(c);
                c.commit();
                return result;
            } catch (SQLException | RuntimeException e) {
                rollback(c, e);
                throw e;
            }
        } catch (SQLException e) {
            throw new OfferingStoreException(name + " failed", e);
        }
    }

    /** Rolls back after a failure; a failing rollback must not replace the original error. */
    private static void rollback(Connection c, Exception original) {
        try {
            c.rollback();
        } catch (SQLException | RuntimeException rollbackFailure) {
            original.addSuppressed(rollbackFailure);
        }
    }

    private void lockOffering(Connection c) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("SELECT capacity FROM offerings WHERE offering_id = ? FOR UPDATE")) {
            ps.setString(1, config.offeringId());
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    throw new OfferingStoreException("Offering row missing: " + config.offeringId(), null);
                }
            }
        }
    }

    /** Reads the stored capacity. The caller already holds the offering row lock, so the value cannot change. */
    private int storedCapacity(Connection c) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("SELECT capacity FROM offerings WHERE offering_id = ?")) {
            ps.setString(1, config.offeringId());
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    throw new OfferingStoreException("Offering row missing: " + config.offeringId(), null);
                }
                return rs.getInt(1);
            }
        }
    }

    /**
     * Creates the offering row if absent. Fails fast if the stored prerequisites differ from the configured ones. A
     * different stored capacity is not an error: an admin can change it at run time, so the stored value wins.
     */
    private void ensureOffering() {
        try (Connection c = ds.getConnection()) {
            c.setAutoCommit(false);
            try {
                try (PreparedStatement ps = c.prepareStatement(
                        "INSERT INTO offerings (offering_id, capacity, prerequisites) VALUES (?, ?, ?) "
                                + "ON CONFLICT (offering_id) DO NOTHING")) {
                    ps.setString(1, config.offeringId());
                    ps.setInt(2, config.capacity());
                    ps.setArray(3, c.createArrayOf("text", config.prerequisites().toArray(new String[0])));
                    ps.executeUpdate();
                }
                try (PreparedStatement ps = c.prepareStatement(
                        "SELECT capacity, prerequisites FROM offerings WHERE offering_id = ?")) {
                    ps.setString(1, config.offeringId());
                    try (ResultSet rs = ps.executeQuery()) {
                        rs.next();
                        Set<String> stored = PostgresLearnerDirectory.toSet(rs.getArray(2));
                        if (!stored.equals(config.prerequisites())) {
                            throw new IllegalStateException("Stored definition of offering " + config.offeringId()
                                    + " differs from configuration (prerequisites); refusing to start.");
                        }
                        if (rs.getInt(1) != config.capacity()) {
                            LOG.log(System.Logger.Level.INFO, "Offering {0}: stored capacity {1} is used, not the "
                                    + "configured {2} (changed at run time).", config.offeringId(), rs.getInt(1),
                                    config.capacity());
                        }
                    }
                }
                c.commit();
            } catch (SQLException | RuntimeException e) {
                rollback(c, e);
                throw e;
            }
        } catch (SQLException e) {
            throw new OfferingStoreException("Cannot initialise offering", e);
        }
    }

    private Optional<String> stateOf(Connection c, String id) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(
                "SELECT state FROM registrations WHERE offering_id = ? AND learner_id = ?")) {
            ps.setString(1, config.offeringId());
            ps.setString(2, id);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? Optional.of(rs.getString(1)) : Optional.empty();
            }
        }
    }

    private int waitlistPosition(Connection c, String id) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(
                "SELECT count(*) FROM registrations WHERE offering_id = ? AND state = 'WAITLISTED' AND queue_seq <= "
                        + "(SELECT queue_seq FROM registrations WHERE offering_id = ? AND learner_id = ?)")) {
            ps.setString(1, config.offeringId());
            ps.setString(2, config.offeringId());
            ps.setString(3, id);
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                return rs.getInt(1);
            }
        }
    }

    private int count(Connection c, String state) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(
                "SELECT count(*) FROM registrations WHERE offering_id = ? AND state = ?")) {
            ps.setString(1, config.offeringId());
            ps.setString(2, state);
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                return rs.getInt(1);
            }
        }
    }

    private WaitlistPage waitlistPage(Connection c, long after, int limit) throws SQLException {
        List<String> ids = new ArrayList<>(limit);
        long lastKey = 0;
        try (PreparedStatement ps = c.prepareStatement(
                "SELECT learner_id, queue_seq FROM registrations WHERE offering_id = ? AND state = 'WAITLISTED' "
                        + "AND queue_seq > ? ORDER BY queue_seq LIMIT ?")) {
            ps.setString(1, config.offeringId());
            ps.setLong(2, after);
            ps.setInt(3, limit + 1);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    if (ids.size() == limit) {
                        return WaitlistPage.of(ids, OptionalLong.of(lastKey)); // someone waits behind this page
                    }
                    ids.add(rs.getString(1));
                    lastKey = rs.getLong(2);
                }
            }
        }
        return WaitlistPage.of(ids, OptionalLong.empty());
    }

    private List<String> ids(Connection c, String state, String orderColumn) throws SQLException {
        List<String> out = new ArrayList<>();
        try (PreparedStatement ps = c.prepareStatement(
                "SELECT learner_id FROM registrations WHERE offering_id = ? AND state = ? ORDER BY " + orderColumn)) {
            ps.setString(1, config.offeringId());
            ps.setString(2, state);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    out.add(rs.getString(1));
                }
            }
        }
        return out;
    }

    private static int update(Connection c, String sql, String... params) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(sql)) {
            for (int i = 0; i < params.length; i++) {
                ps.setString(i + 1, params[i]);
            }
            return ps.executeUpdate();
        }
    }
}
