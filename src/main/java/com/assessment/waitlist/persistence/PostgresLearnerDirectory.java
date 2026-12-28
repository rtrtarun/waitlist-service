package com.assessment.waitlist.persistence;

import com.assessment.waitlist.api.LearnerRegistry;
import com.assessment.waitlist.model.Learner;
import com.assessment.waitlist.model.LearnerIds;
import java.sql.Array;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Optional;
import java.util.Set;
import javax.sql.DataSource;

/** PostgreSQL-backed learner store. */
public final class PostgresLearnerDirectory implements LearnerRegistry {
    private final DataSource ds;

    public PostgresLearnerDirectory(DataSource ds) {
        this.ds = java.util.Objects.requireNonNull(ds);
    }

    @Override
    public Learner registerLearner(String learnerId, Set<String> completedCourses) {
        Learner learner = new Learner(learnerId, completedCourses); // validates before touching the database
        String sql = "INSERT INTO learners (learner_id, completed_courses) VALUES (?, ?) "
                + "ON CONFLICT (learner_id) DO UPDATE SET completed_courses = EXCLUDED.completed_courses, updated_at = now()";
        try (Connection c = ds.getConnection(); PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setString(1, learner.learnerId());
            ps.setArray(2, toArray(c, learner.completedCourses()));
            ps.executeUpdate();
            return learner;
        } catch (SQLException e) {
            throw new OfferingStoreException("registerLearner failed", e);
        }
    }

    @Override
    public Learner updateCompletedCourses(String learnerId, Set<String> completedCourses) {
        Learner learner = new Learner(learnerId, completedCourses);
        String sql = "UPDATE learners SET completed_courses = ?, updated_at = now() WHERE learner_id = ?";
        try (Connection c = ds.getConnection(); PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setArray(1, toArray(c, learner.completedCourses()));
            ps.setString(2, learner.learnerId());
            if (ps.executeUpdate() == 0) {
                throw new IllegalArgumentException("Learner is not registered: " + learnerId);
            }
            return learner;
        } catch (SQLException e) {
            throw new OfferingStoreException("updateCompletedCourses failed", e);
        }
    }

    @Override
    public boolean removeLearner(String learnerId) {
        if (learnerId == null) {
            return false;
        }
        try (Connection c = ds.getConnection();
                PreparedStatement ps = c.prepareStatement("DELETE FROM learners WHERE learner_id = ?")) {
            ps.setString(1, learnerId);
            return ps.executeUpdate() > 0;
        } catch (SQLException e) {
            throw new OfferingStoreException("removeLearner failed", e);
        }
    }

    @Override
    public Optional<Learner> findLearner(String learnerId) {
        if (learnerId == null) {
            return Optional.empty();
        }
        try (Connection c = ds.getConnection()) {
            return find(c, learnerId);
        } catch (SQLException e) {
            throw new OfferingStoreException("findLearner failed", e);
        }
    }

    /** Reads on the caller's connection so the offering transaction never needs a second pooled connection. */
    Optional<Learner> find(Connection c, String learnerId) throws SQLException {
        if (!LearnerIds.isValid(learnerId)) {
            return Optional.empty(); // also a row stored before O6, which Learner would refuse to construct
        }
        try (PreparedStatement ps = c.prepareStatement("SELECT completed_courses FROM learners WHERE learner_id = ?")) {
            ps.setString(1, learnerId);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    return Optional.empty();
                }
                return Optional.of(new Learner(learnerId, toSet(rs.getArray(1))));
            }
        }
    }

    static Set<String> toSet(Array array) throws SQLException {
        if (array == null) {
            return Set.of();
        }
        return Set.copyOf(java.util.Arrays.asList((String[]) array.getArray()));
    }

    private static Array toArray(Connection c, Set<String> values) throws SQLException {
        return c.createArrayOf("text", values.toArray(new String[0]));
    }
}
