package net.ximatai.muyun.database.core.orm;

import net.ximatai.muyun.database.core.IDatabaseOperations;
import net.ximatai.muyun.database.core.builder.ColumnType;
import net.ximatai.muyun.database.core.metadata.DBInfo;
import net.ximatai.muyun.database.core.sql.SqlPlanBuilder.PreparedSql;

import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

record SingleTableReadPlan(String table, DBInfo.Type type, CriteriaColumnResolver columns,
                           CompiledCriteria filter) {

    PreparedSql select(String projection, PageRequest page, Sort... sorts) {
        List<String> order = sorts == null ? List.of() : Arrays.stream(sorts)
                .filter(Objects::nonNull)
                .map(sort -> quote(resolveColumn(sort.getField())) + " " + sort.getDirection().name())
                .toList();
        String sql = selectFrom(projection) + where(filter.getSql()) + orderBy(order);
        if (page == null) {
            return new PreparedSql(sql, filter.getParams());
        }
        Map<String, Object> params = new HashMap<>(filter.getParams());
        params.put("limit", page.getLimit());
        params.put("offset", page.getOffset());
        return new PreparedSql(sql + " LIMIT :limit OFFSET :offset", params);
    }

    String selectFrom(String projection) {
        return "SELECT " + projection + " FROM " + table;
    }

    static String where(String condition) {
        return condition.isBlank() ? "" : " WHERE " + condition;
    }

    static String and(String left, String right) {
        return left.isBlank() ? right : "(" + left + ") AND (" + right + ")";
    }

    static String orderBy(List<String> parts) {
        return parts.isEmpty() ? "" : " ORDER BY " + String.join(", ", parts);
    }

    List<Map<String, Object>> query(IDatabaseOperations<?> operations, String projection,
                                    PageRequest page, Sort... sorts) {
        PreparedSql sql = select(projection, page, sorts);
        return operations.query(sql.sql(), sql.params());
    }

    long count(IDatabaseOperations<?> operations) {
        return count(operations, table, filter.getSql(), filter.getParams());
    }

    static long count(IDatabaseOperations<?> operations, String from, String condition, Map<String, Object> params) {
        Long count = CountValueResolver.resolve(operations.row(
                "SELECT COUNT(*) AS total_count FROM " + from + where(condition), params));
        return count == null ? 0L : count;
    }

    boolean exists(IDatabaseOperations<?> operations) {
        Map<String, Object> row = operations.row(selectFrom("1") + where(filter.getSql()) + " LIMIT 1",
                filter.getParams());
        return row != null && !row.isEmpty();
    }

    String resolveColumn(String field) {
        String column = field == null || field.isBlank() ? null : columns.resolveColumnName(field);
        if (!SqlIdentifiers.isSafe(column)) {
            throw new OrmException(OrmException.Code.INVALID_CRITERIA, "Unknown or unsafe field: " + field);
        }
        return column;
    }

    String quote(String column) {
        return SqlIdentifiers.quote(column, type);
    }

    static boolean supportsKey(FieldMeta field) {
        ColumnType type = field.getColumnType();
        return type == ColumnType.UUID || AggregateCapabilities.isGroupable(type);
    }

    static Object columnValue(Map<String, Object> row, String column) {
        if (row.containsKey(column)) {
            return row.get(column);
        }
        for (Map.Entry<String, Object> entry : row.entrySet()) {
            if (column.equalsIgnoreCase(entry.getKey())) {
                return entry.getValue();
            }
        }
        return null;
    }
}
