package net.ximatai.muyun.database.core.orm;

import net.ximatai.muyun.database.core.IDatabaseOperations;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;

final class AggregateRead {
    private final AggregateQuery query;
    private final DatabaseValueConverter converter;
    private final Map<String, Output> outputs = new LinkedHashMap<>();
    private final Map<String, Object> parameters;
    private final String select;

    AggregateRead(SingleTableReadPlan plan, TableMeta metadata, AggregateQuery query,
                  DatabaseValueConverter converter) {
        this.query = Objects.requireNonNull(query, "aggregateQuery must not be null");
        this.converter = converter;
        this.parameters = new HashMap<>(plan.filter().getParams());
        var groups = new LinkedHashSet<String>();
        for (String key : query.groupByFields()) {
            FieldMeta field = resolveField(plan, metadata, key);
            AggregateCapabilities.validateGroupBy(field, key);
            String expression = plan.quote(field.getColumnName());
            if (!groups.add(expression)) {
                throw new OrmException(OrmException.Code.INVALID_CRITERIA, "Duplicate aggregate group-by column: " + key);
            }
            outputs.put(key, new Output(alias(metadata, "g" + (groups.size() - 1)), expression, field, null));
        }
        int selectionIndex = 0;
        for (AggregateSelection selection : query.selections()) {
            FieldMeta field = selection.field() == null ? null : resolveField(plan, metadata, selection.field());
            AggregateCapabilities.validateSelection(selection, field);
            String argument = field == null ? "*" : plan.quote(field.getColumnName());
            outputs.put(selection.key(), new Output(alias(metadata, "a" + selectionIndex++), selection.operation().name()
                    + "(" + argument + ")", field, selection));
        }

        List<String> projection = outputs.values().stream().map(output -> output.expression() + " AS " + output.alias()).toList();
        String sql = plan.selectFrom(String.join(", ", projection)) + SingleTableReadPlan.where(plan.filter().getSql());
        if (!groups.isEmpty()) {
            sql += " GROUP BY " + String.join(", ", groups);
        }
        if (!query.having().isEmpty()) {
            sql += " HAVING " + having();
        }
        this.select = sql;
    }

    AggregateResult execute(IDatabaseOperations<?> operations) {
        return new AggregateResult(query, read(operations, query.limit(), null));
    }

    PageResult<AggregateRow> page(IDatabaseOperations<?> operations, PageRequest page) {
        Objects.requireNonNull(page, "page must not be null");
        // Resolve order even when the page is empty.
        String order = orderBy(true);
        long total = SingleTableReadPlan.count(operations, "(" + select + ") AS aggregate_groups", "", parameters);
        if (query.limit() != null) {
            total = Math.min(total, query.limit());
        }
        if (total <= page.getOffset()) {
            return PageResult.of(List.of(), total, page);
        }

        int limit = query.limit() == null ? page.getLimit() : Math.min(page.getLimit(), query.limit() - page.getOffset());
        return PageResult.of(read(operations, limit, page.getOffset(), order), total, page);
    }

    private List<AggregateRow> read(IDatabaseOperations<?> operations, Integer limit, Integer offset) {
        return read(operations, limit, offset, orderBy(limit != null));
    }

    private List<AggregateRow> read(IDatabaseOperations<?> operations, Integer limit, Integer offset, String order) {
        String sql = select + order;
        Map<String, Object> binds = new HashMap<>(parameters);
        if (limit != null) {
            sql += " LIMIT :aggregate_limit";
            binds.put("aggregate_limit", limit);
        }
        if (offset != null) {
            sql += " OFFSET :aggregate_offset";
            binds.put("aggregate_offset", offset);
        }
        return operations.query(sql, binds).stream().map(this::mapRow).toList();
    }

    private AggregateRow mapRow(Map<String, Object> row) {
        Map<String, Object> result = new LinkedHashMap<>();
        outputs.forEach((key, output) -> {
            Object value = SingleTableReadPlan.columnValue(row, output.alias());
            try {
                Object mapped = output.selection() == null
                        ? FieldValueCodec.fromDatabaseValue(value, output.field(), converter)
                        : AggregateCapabilities.normalizeSelectionValue(value, output.selection(), output.field(), converter);
                result.put(key, mapped);
            } catch (OrmException ex) {
                throw ex;
            } catch (RuntimeException ex) {
                throw new OrmException(OrmException.Code.INVALID_ENTITY, ex.getMessage(), ex);
            }
        });
        return new AggregateRow(result);
    }

    private String having() {
        List<String> clauses = new ArrayList<>();
        for (AggregateHaving predicate : query.having()) {
            Output output = requireOutput(predicate.key());
            String comparison = output.expression() + " " + predicate.operator().sql();
            if (!predicate.operator().nullTest()) {
                String bind = "having_" + clauses.size();
                parameters.put(bind, threshold(output, predicate.value()));
                comparison += " :" + bind;
            }
            clauses.add(comparison);
        }
        return String.join(" AND ", clauses);
    }

    private Object threshold(Output output, Object value) {
        if (output.selection() != null) {
            switch (output.selection().operation()) {
                case COUNT, SUM, AVG -> {
                    if (!(value instanceof Number)) {
                        throw new OrmException(OrmException.Code.INVALID_CRITERIA, "Numeric HAVING threshold requires a Number");
                    }
                    return value;
                }
                default -> { }
            }
        }
        Object converted = FieldValueCodec.toDatabaseValue(output.field(), value, converter);
        if (converted == null) {
            throw new OrmException(OrmException.Code.INVALID_CRITERIA, "HAVING threshold must convert to a non-null value");
        }
        return converted;
    }

    private String orderBy(boolean paginated) {
        Map<String, SortDirection> order = new LinkedHashMap<>();
        for (Sort sort : query.sorts()) {
            requireOutput(sort.getField());
            if (order.putIfAbsent(sort.getField(), sort.getDirection()) != null) {
                throw new OrmException(OrmException.Code.INVALID_CRITERIA, "Duplicate aggregate sort key: " + sort.getField());
            }
        }
        if (paginated || !order.isEmpty()) {
            query.groupByFields().forEach(key -> order.putIfAbsent(key, SortDirection.ASC));
        }
        List<String> parts = new ArrayList<>();
        order.forEach((key, direction) -> {
            String expression = outputs.get(key).expression();
            parts.add("(" + expression + " IS NULL) ASC");
            parts.add(expression + " " + direction.name());
        });
        return SingleTableReadPlan.orderBy(parts);
    }

    private Output requireOutput(String key) {
        Output output = outputs.get(key);
        if (output == null) {
            throw new OrmException(OrmException.Code.INVALID_CRITERIA, "Unknown aggregate result key: " + key);
        }
        return output;
    }

    private static FieldMeta resolveField(SingleTableReadPlan plan, TableMeta metadata, String field) {
        return metadata.findByColumnName(plan.resolveColumn(field));
    }

    private static String alias(TableMeta metadata, String name) {
        while (metadata.findByColumnName(name) != null) {
            name += "_";
        }
        return name;
    }

    private record Output(String alias, String expression, FieldMeta field, AggregateSelection selection) {
    }
}
