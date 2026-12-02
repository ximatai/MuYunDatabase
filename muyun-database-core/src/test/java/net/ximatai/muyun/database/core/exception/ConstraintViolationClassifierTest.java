package net.ximatai.muyun.database.core.exception;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.sql.BatchUpdateException;
import java.sql.SQLException;
import java.util.Optional;

import static net.ximatai.muyun.database.core.exception.ConstraintViolation.Kind.NOT_NULL;
import static net.ximatai.muyun.database.core.exception.ConstraintViolation.Kind.UNIQUE;
import static net.ximatai.muyun.database.core.metadata.DBInfo.Type.MYSQL;
import static net.ximatai.muyun.database.core.metadata.DBInfo.Type.POSTGRESQL;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ConstraintViolationClassifierTest {

    @Test
    void recognizesPostgresSqlStatesWithoutPgjdbc() {
        SQLException original = new SQLException("private SQL and values", "23505");
        RuntimeException wrapper = new RuntimeException(original);

        var unique = ConstraintViolationClassifier.classify(wrapper, POSTGRESQL).orElseThrow();
        assertEquals(new ConstraintViolation(UNIQUE, Optional.empty(), Optional.empty()), unique);
        assertEquals("ConstraintViolation[kind=UNIQUE]", unique.toString());
        assertSame(original, wrapper.getCause());
        assertEquals(NOT_NULL, ConstraintViolationClassifier
                .classify(new SQLException("colonne obligatoire", "23502"), POSTGRESQL).orElseThrow().kind());
    }

    @Test
    void requiresBothMysqlIntegritySqlStateAndVendorCode() {
        SQLException duplicate = new SQLException("driver message", "23000", 1062);
        SQLException missing = new SQLException("driver message", "23000", 1048);

        assertEquals(UNIQUE, ConstraintViolationClassifier.classify(duplicate, MYSQL).orElseThrow().kind());
        assertEquals(NOT_NULL, ConstraintViolationClassifier.classify(missing, MYSQL).orElseThrow().kind());
        assertTrue(ConstraintViolationClassifier.classify(duplicate, POSTGRESQL).isEmpty());
        assertTrue(ConstraintViolationClassifier.classify(new SQLException("wrong state", "42000", 1062), MYSQL).isEmpty());
        assertTrue(ConstraintViolationClassifier.classify(new SQLException("wrong dialect", "23505"), MYSQL).isEmpty());
        assertTrue(ConstraintViolationClassifier.classify(new SQLException("foreign key", "23000", 1452), MYSQL).isEmpty());
        assertTrue(ConstraintViolationClassifier.classify(new SQLException("generic", "23000"), MYSQL).isEmpty());
    }

    @ParameterizedTest
    @ValueSource(strings = {"40001", "23503", "23514", "23000", ""})
    void ignoresUnsupportedPostgresSqlStates(String sqlState) {
        SQLException failure = new SQLException("duplicate key and null column", sqlState);

        assertTrue(ConstraintViolationClassifier.classify(failure, POSTGRESQL).isEmpty());
    }

    @Test
    void followsJdbcNextExceptionEvenWhenJdbiAlsoSuppressesIt() {
        BatchUpdateException batch = new BatchUpdateException();
        SQLException original = new SQLException("driver message", "23505");
        batch.setNextException(original);
        batch.addSuppressed(original);
        batch.addSuppressed(new SQLException("cleanup message", "23502"));

        assertEquals(UNIQUE, ConstraintViolationClassifier.classify(new RuntimeException(batch), POSTGRESQL)
                .orElseThrow().kind());
        assertSame(original, batch.getNextException());
        assertSame(original, batch.getSuppressed()[0]);
    }

    @Test
    void ignoresSuppressedOnlyConstraintEvenOnABatchException() {
        BatchUpdateException batch = new BatchUpdateException();
        batch.addSuppressed(new SQLException("cleanup message", "23505"));

        assertTrue(ConstraintViolationClassifier.classify(batch, POSTGRESQL).isEmpty());
    }

    @Test
    void handlesCyclesInCauseAndJdbcNextExceptionChains() {
        SQLException original = new SQLException("driver message", "23505");
        SQLException wrapper = new SQLException();
        wrapper.setNextException(original);
        original.setNextException(wrapper);
        wrapper.initCause(original);
        original.initCause(wrapper);

        assertEquals(UNIQUE, ConstraintViolationClassifier.classify(wrapper, POSTGRESQL).orElseThrow().kind());
    }

    @ParameterizedTest
    @ValueSource(strings = {"23502", "23503"})
    void returnsEmptyWhenPrimaryAndChainedConstraintKindsDisagree(String state) {
        SQLException unique = new SQLException("duplicate", "23505");
        SQLException other = new SQLException("different constraint", state);
        SQLException wrapper = new SQLException(unique);
        wrapper.setNextException(other);

        assertTrue(ConstraintViolationClassifier.classify(wrapper, POSTGRESQL).isEmpty());
    }
}
