package net.ximatai.muyun.database.core.exception;

import net.ximatai.muyun.database.core.exception.ConstraintViolation.Kind;
import net.ximatai.muyun.database.core.metadata.DBInfo;

import java.lang.reflect.Method;
import java.sql.SQLException;
import java.util.ArrayDeque;
import java.util.Collections;
import java.util.Deque;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/** Classifies JDBC constraint violations without changing the original failure. */
public final class ConstraintViolationClassifier {

    private static final String PG_EXCEPTION_CLASS = "org.postgresql.util.PSQLException";

    private ConstraintViolationClassifier() {
    }

    /**
     * Searches causes and JDBC next exceptions for a unique or not-null violation.
     * PostgreSQL uses SQLStates {@code 23505} and {@code 23502}. MySQL uses SQLState {@code 23000}
     * with vendor codes {@code 1062} and {@code 1048}, respectively.
     * pgjdbc can supply identifiers through its structured error fields.
     * Suppressed exceptions are ignored because they may come from cleanup. Jdbi's batch errors
     * remain available through the JDBC chain even when Jdbi also adds them as suppressed exceptions.
     * An empty result indicates that no supported violation was found or that the chain contains
     * conflicting kinds or identifiers. A specifically identified integrity error outside the supported kinds
     * also prevents classification. Metadata is taken from a single matching exception whose
     * fields agree with and cover the identifiers reported by the other matching exceptions.
     *
     * @param failure the original failure or a wrapper around it
     * @param databaseType the database that executed the operation
     * @return the classification, if one can be determined
     */
    public static Optional<ConstraintViolation> classify(Throwable failure, DBInfo.Type databaseType) {
        Objects.requireNonNull(failure, "failure");
        Objects.requireNonNull(databaseType, "databaseType");
        Set<Throwable> seen = Collections.newSetFromMap(new IdentityHashMap<>());
        Deque<Throwable> pending = new ArrayDeque<>();
        pending.push(failure);
        Set<ConstraintViolation> candidates = new HashSet<>();
        ConstraintViolation mostDetailed = null;
        while (!pending.isEmpty()) {
            Throwable current = pending.pop();
            if (!seen.add(current)) {
                continue;
            }
            Throwable cause = current.getCause();
            if (cause != null) {
                pending.push(cause);
            }
            if (!(current instanceof SQLException sqlException)) {
                continue;
            }
            SQLException next = sqlException.getNextException();
            if (next != null) {
                pending.push(next);
            }
            Kind kind = classifySqlException(sqlException, databaseType);
            if (kind == null) {
                if (isOtherIntegrityViolation(sqlException, databaseType)) {
                    return Optional.empty();
                }
                continue;
            }
            ConstraintViolation candidate = databaseType == DBInfo.Type.POSTGRESQL
                    ? postgresViolation(sqlException, kind)
                    : new ConstraintViolation(kind, Optional.empty(), Optional.empty());
            candidates.add(candidate);
            if (mostDetailed == null || identifierCount(candidate) > identifierCount(mostDetailed)) {
                mostDetailed = candidate;
            }
        }
        for (ConstraintViolation candidate : candidates) {
            if (!describes(mostDetailed, candidate)) {
                return Optional.empty();
            }
        }
        return Optional.ofNullable(mostDetailed);
    }

    private static boolean isOtherIntegrityViolation(SQLException exception, DBInfo.Type databaseType) {
        String sqlState = exception.getSQLState();
        return sqlState != null && sqlState.startsWith("23")
                && (!"23000".equals(sqlState) || (databaseType == DBInfo.Type.MYSQL && exception.getErrorCode() != 0));
    }

    private static int identifierCount(ConstraintViolation violation) {
        return (violation.constraintName().isPresent() ? 1 : 0) + (violation.columnName().isPresent() ? 1 : 0);
    }

    private static Kind classifySqlException(SQLException exception, DBInfo.Type databaseType) {
        String sqlState = exception.getSQLState();
        return switch (databaseType) {
            case POSTGRESQL -> {
                if ("23505".equals(sqlState)) {
                    yield Kind.UNIQUE;
                }
                yield "23502".equals(sqlState) ? Kind.NOT_NULL : null;
            }
            case MYSQL -> {
                if (!"23000".equals(sqlState)) {
                    yield null;
                }
                yield switch (exception.getErrorCode()) {
                    case 1062 -> Kind.UNIQUE;
                    case 1048 -> Kind.NOT_NULL;
                    default -> null;
                };
            }
        };
    }

    private static boolean describes(ConstraintViolation candidate, ConstraintViolation other) {
        return candidate.kind() == other.kind()
                && (other.constraintName().isEmpty() || other.constraintName().equals(candidate.constraintName()))
                && (other.columnName().isEmpty() || other.columnName().equals(candidate.columnName()));
    }

    private static ConstraintViolation postgresViolation(SQLException exception, Kind kind) {
        // Find the public pgjdbc type on the actual exception's class path, even with an isolated driver loader.
        for (Class<?> type = exception.getClass(); type != null; type = type.getSuperclass()) {
            if (PG_EXCEPTION_CLASS.equals(type.getName())) {
                try {
                    Method accessor = type.getMethod("getServerErrorMessage");
                    Object fields = accessor.invoke(exception);
                    if (fields != null) {
                        Class<?> fieldType = accessor.getReturnType();
                        return new ConstraintViolation(kind,
                                identifier(fieldType.getMethod("getConstraint"), fields),
                                identifier(fieldType.getMethod("getColumn"), fields));
                    }
                } catch (ReflectiveOperationException | LinkageError | SecurityException ignored) {
                    // SQLState is still available if the optional driver API cannot be read.
                }
                break;
            }
        }
        return new ConstraintViolation(kind, Optional.empty(), Optional.empty());
    }

    private static Optional<String> identifier(Method accessor, Object fields) throws ReflectiveOperationException {
        Object value = accessor.invoke(fields);
        return value instanceof String name && !name.isEmpty() ? Optional.of(name) : Optional.empty();
    }
}
