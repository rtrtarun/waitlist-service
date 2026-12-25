package com.assessment.waitlist.persistence;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.assessment.waitlist.model.OfferingConfig;
import java.lang.reflect.Proxy;
import java.sql.Array;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;

/** Error paths that a healthy database cannot produce, so JDBC is faked; no PostgreSQL needed. */
class PostgresRollbackFailureTest {
    private static final OfferingConfig CONFIG = new OfferingConfig("CS201", 1, Set.of());

    private final SQLException queryFailure = new SQLException("query failed");
    private final SQLException rollbackFailure = new SQLException("rollback failed");
    private final AtomicBoolean broken = new AtomicBoolean();
    private final AtomicBoolean rowMissing = new AtomicBoolean();

    @Test
    void ensureOfferingKeepsOriginalErrorWhenRollbackFails() {
        broken.set(true);
        OfferingStoreException e = assertThrows(OfferingStoreException.class, this::service);
        assertSame(queryFailure, e.getCause());
        assertArrayEquals(new Throwable[] {rollbackFailure}, queryFailure.getSuppressed());
    }

    @Test
    void operationKeepsOriginalErrorWhenRollbackFails() {
        PostgresCourseOfferingService service = service();
        broken.set(true);
        OfferingStoreException e = assertThrows(OfferingStoreException.class, service::getSnapshot);
        assertSame(queryFailure, e.getCause());
        assertArrayEquals(new Throwable[] {rollbackFailure}, queryFailure.getSuppressed());
    }

    @Test
    void missingOfferingRowIsAStoreError() {
        PostgresCourseOfferingService service = service();
        rowMissing.set(true);
        assertThrows(OfferingStoreException.class, service::getSnapshot);
    }

    private PostgresCourseOfferingService service() {
        DataSource ds = fake(DataSource.class);
        return new PostgresCourseOfferingService(ds, CONFIG, new PostgresLearnerDirectory(ds));
    }

    private <T> T fake(Class<T> type) {
        return type.cast(Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[] {type}, (p, method, args) -> {
            switch (method.getName()) {
                case "getConnection":
                    return fake(Connection.class);
                case "prepareStatement":
                    if (broken.get()) {
                        throw queryFailure;
                    }
                    return fake(PreparedStatement.class);
                case "rollback":
                    if (broken.get()) {
                        throw rollbackFailure;
                    }
                    return null;
                case "executeQuery":
                    return fake(ResultSet.class);
                case "executeUpdate":
                    return 0;
                case "next":
                    return !rowMissing.get();
                case "getInt":
                    return CONFIG.capacity();
                case "getArray":
                    return method.getDeclaringClass() == Array.class ? new String[0] : fake(Array.class);
                default:
                    return null;
            }
        }));
    }
}
