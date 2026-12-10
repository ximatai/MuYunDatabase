package net.ximatai.muyun.database.jdbi;

import org.jdbi.v3.core.Handle;
import org.jdbi.v3.core.Jdbi;
import org.jdbi.v3.core.config.JdbiConfig;

import java.sql.SQLException;
import java.util.ArrayDeque;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Objects;
import java.util.function.BooleanSupplier;
import java.util.function.Function;

/** Transaction ownership for MuYun writes on a Jdbi instance. */
public final class JdbiWrites {

    private static final int MAX_ATTEMPTS = 3;

    private JdbiWrites() {
    }

    /** The predicate must identify a transaction managing connections from this Jdbi data source. */
    public static void detectExternalTransaction(Jdbi jdbi, BooleanSupplier isActive) {
        jdbi.getConfig(ExternalTransaction.class).active = Objects.requireNonNull(isActive);
    }

    public static <R> R execute(Jdbi jdbi, boolean transactional, boolean replayable, Function<Handle, R> action) {
        return jdbi.withHandle(handle -> {
            if (handle.getConfig(ExternalTransaction.class).isActive() || handle.isInTransaction()) {
                return action.apply(handle);
            }
            for (int attempt = 1; ; attempt++) {
                try {
                    if (transactional) {
                        return handle.inTransaction(action::apply);
                    }
                    return action.apply(handle);
                } catch (RuntimeException failure) {
                    if (!replayable || attempt >= MAX_ATTEMPTS || !isRetryable(failure)) {
                        throw failure;
                    }
                    try {
                        Thread.sleep(20L * attempt);
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                        throw failure;
                    }
                }
            }
        });
    }

    private static boolean isRetryable(Throwable failure) {
        var seen = Collections.newSetFromMap(new IdentityHashMap<Throwable, Boolean>());
        var pending = new ArrayDeque<Throwable>();
        pending.add(failure);
        while (!pending.isEmpty()) {
            Throwable current = pending.remove();
            if (!seen.add(current)) {
                continue;
            }
            if (current.getCause() != null) {
                pending.add(current.getCause());
            }
            if (current instanceof SQLException sql) {
                String state = sql.getSQLState();
                int code = sql.getErrorCode();
                if ("40001".equals(state) || "40P01".equals(state) || "55P03".equals(state)
                        || code == 1213 || code == 1205) {
                    return true;
                }
                if (sql.getNextException() != null) {
                    pending.add(sql.getNextException());
                }
            }
        }
        return false;
    }

    public static final class ExternalTransaction implements JdbiConfig<ExternalTransaction> {
        private BooleanSupplier active = () -> false;

        boolean isActive() {
            return active.getAsBoolean();
        }

        @Override
        public ExternalTransaction createCopy() {
            var copy = new ExternalTransaction();
            copy.active = active;
            return copy;
        }
    }
}
