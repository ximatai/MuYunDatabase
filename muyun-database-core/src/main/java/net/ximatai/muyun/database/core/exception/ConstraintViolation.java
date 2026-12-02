package net.ximatai.muyun.database.core.exception;

import java.util.Objects;
import java.util.Optional;

/**
 * A classified database constraint violation with any identifiers reported in structured driver fields.
 * Identifiers retain their original case and may be absent. The string representation includes only the kind.
 *
 * @param kind the kind of constraint that failed
 * @param constraintName the reported constraint name, if available
 * @param columnName the reported column name, if available
 */
public record ConstraintViolation(Kind kind, Optional<String> constraintName, Optional<String> columnName) {

    /** The supported categories of integrity violations. */
    public enum Kind {
        /** A uniqueness requirement failed, including a duplicate primary key. */
        UNIQUE,
        /** A value required by a not-null constraint was missing. */
        NOT_NULL
    }

    public ConstraintViolation {
        Objects.requireNonNull(kind, "kind");
        Objects.requireNonNull(constraintName, "constraintName");
        Objects.requireNonNull(columnName, "columnName");
    }

    @Override
    public String toString() {
        return "ConstraintViolation[kind=" + kind + "]";
    }
}
