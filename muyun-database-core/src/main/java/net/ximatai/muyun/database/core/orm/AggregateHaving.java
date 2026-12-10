package net.ximatai.muyun.database.core.orm;

import java.util.Objects;

/** An AND-combined predicate on a projected group key or metric. */
public record AggregateHaving(String key, Operator operator, Object value) {
    public AggregateHaving {
        if (key == null || key.isBlank()) {
            throw new IllegalArgumentException("HAVING key must not be blank");
        }
        key = key.trim();
        Objects.requireNonNull(operator, "HAVING operator must not be null");
        if (operator.nullTest() != (value == null)) {
            throw new IllegalArgumentException("HAVING comparisons require a value and NULL tests take no value");
        }
    }

    public enum Operator {
        EQ("="), NE("<>"), GT(">"), GE(">="), LT("<"), LE("<="),
        IS_NULL("IS NULL"), IS_NOT_NULL("IS NOT NULL");

        private final String sql;

        Operator(String sql) {
            this.sql = sql;
        }

        String sql() {
            return sql;
        }

        boolean nullTest() {
            return this == IS_NULL || this == IS_NOT_NULL;
        }
    }
}
