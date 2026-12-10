package net.ximatai.muyun.database.core.orm;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.HashSet;
import java.util.Objects;
import java.util.Set;

/**
 * A metadata-safe, single-table aggregate projection over a {@link Criteria} result set.
 */
public record AggregateQuery(List<String> groupByFields, List<AggregateSelection> selections,
                             List<AggregateHaving> having, List<Sort> sorts, Integer limit) {
    public AggregateQuery(List<String> groupByFields, List<AggregateSelection> selections) {
        this(groupByFields, selections, List.of(), List.of(), null);
    }

    public AggregateQuery {
        groupByFields = groupByFields == null ? List.of() : new ArrayList<>(groupByFields);
        selections = selections == null ? List.of() : new ArrayList<>(selections);
        if (selections.isEmpty()) throw new IllegalArgumentException("aggregate query requires at least one selection");
        if (selections.stream().anyMatch(Objects::isNull)) {
            throw new IllegalArgumentException("aggregate selection must not be null");
        }
        groupByFields = groupByFields.stream().map(AggregateQuery::normalizeGroupByField).toList();
        Set<String> groupByKeys = new HashSet<>(groupByFields);
        if (groupByKeys.size() != groupByFields.size()) {
            throw new IllegalArgumentException("duplicate aggregate group-by field");
        }
        if (selections.stream().map(AggregateSelection::key).distinct().count() != selections.size()) {
            throw new IllegalArgumentException("duplicate aggregate selection key");
        }
        if (selections.stream().map(AggregateSelection::key).anyMatch(groupByKeys::contains)) {
            throw new IllegalArgumentException("aggregate selection key must not duplicate a group-by field");
        }
        selections = List.copyOf(selections);
        having = List.copyOf(having);
        sorts = List.copyOf(sorts);
        if (limit != null && limit <= 0) {
            throw new IllegalArgumentException("aggregate limit must be > 0");
        }
    }
    public static AggregateQuery of(List<AggregateSelection> selections) { return new AggregateQuery(List.of(), selections); }
    public static AggregateQuery groupBy(List<String> fields, List<AggregateSelection> selections) {
        return new AggregateQuery(fields, selections);
    }

    /** Starts a fluent aggregate projection definition. */
    public static Builder builder() {
        return new Builder();
    }

    private static String normalizeGroupByField(String field) {
        if (field == null || field.isBlank()) {
            throw new IllegalArgumentException("aggregate group-by field must not be blank");
        }
        return field.trim();
    }

    /** Fluent builder for a metadata-safe aggregate projection. */
    public static final class Builder {
        private final List<String> groupByFields = new ArrayList<>();
        private final List<AggregateSelection> selections = new ArrayList<>();
        private final List<AggregateHaving> having = new ArrayList<>();
        private final List<Sort> sorts = new ArrayList<>();
        private Integer limit;

        public Builder groupBy(String... fields) {
            if (fields != null) {
                groupByFields.addAll(Arrays.asList(fields));
            }
            return this;
        }

        public Builder count(String key) {
            selections.add(AggregateSelection.count(key));
            return this;
        }

        public Builder sum(String field, String key) {
            return add(key, AggregateOperation.SUM, field);
        }

        public Builder avg(String field, String key) {
            return add(key, AggregateOperation.AVG, field);
        }

        public Builder min(String field, String key) {
            return add(key, AggregateOperation.MIN, field);
        }

        public Builder max(String field, String key) {
            return add(key, AggregateOperation.MAX, field);
        }

        public Builder having(String key, AggregateHaving.Operator operator, Object value) {
            having.add(new AggregateHaving(key, operator, value));
            return this;
        }

        public Builder having(String key, AggregateHaving.Operator operator) {
            return having(key, operator, null);
        }

        public Builder orderBy(Sort... order) {
            sorts.addAll(Arrays.asList(order));
            return this;
        }

        public Builder top(int limit) {
            this.limit = limit;
            return this;
        }

        public AggregateQuery build() {
            return new AggregateQuery(groupByFields, selections, having, sorts, limit);
        }

        private Builder add(String key, AggregateOperation operation, String field) {
            selections.add(AggregateSelection.of(key, operation, field));
            return this;
        }
    }
}
