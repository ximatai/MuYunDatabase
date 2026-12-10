package net.ximatai.muyun.database.core.orm;

import net.ximatai.muyun.database.core.IDatabaseOperations;
import net.ximatai.muyun.database.core.metadata.DBInfo;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;

final class SeekRead {

    private SeekRead() {
    }

    static <T> CursorPage<T> execute(IDatabaseOperations<?> operations, SingleTableReadPlan plan, TableMeta metadata,
                                     List<FieldMeta> fields, int limit, SeekCursor after, Sort[] sorts,
                                     Function<Map<String, Object>, T> mapper) {
        if (limit <= 0) {
            throw new IllegalArgumentException("seek limit must be > 0");
        }
        FieldMeta id = metadata.getIdField();
        if (id == null) {
            throw new OrmException(OrmException.Code.INVALID_MAPPING, "Seek requires a mapped primary key");
        }

        Map<String, SortDirection> directions = new LinkedHashMap<>();
        if (sorts != null) {
            for (Sort sort : sorts) {
                if (sort == null) {
                    continue;
                }
                String column = plan.resolveColumn(sort.getField());
                FieldMeta field = metadata.findByColumnName(column);
                if (!SingleTableReadPlan.supportsKey(field)) {
                    throw new OrmException(OrmException.Code.INVALID_CRITERIA,
                            "Seek does not support " + field.getColumnType() + " field: " + sort.getField());
                }
                if (directions.putIfAbsent(column, sort.getDirection()) != null) {
                    throw new OrmException(OrmException.Code.INVALID_CRITERIA, "Duplicate seek sort column: " + column);
                }
            }
        }
        if (!SingleTableReadPlan.supportsKey(id)) {
            throw new OrmException(OrmException.Code.INVALID_MAPPING, "Unsupported seek primary key type: " + id.getColumnType());
        }
        directions.putIfAbsent(id.getColumnName(), SortDirection.ASC);

        List<SeekCursor.Order> order = directions.entrySet().stream()
                .map(entry -> new SeekCursor.Order(entry.getKey(), entry.getValue())).toList();
        int idPosition = List.copyOf(directions.keySet()).indexOf(id.getColumnName());
        if (after != null && (!plan.table().equals(after.table()) || !order.equals(after.order())
                || after.values().get(idPosition) == null)) {
            throw new OrmException(OrmException.Code.INVALID_CRITERIA, "Cursor does not match the table and effective seek order");
        }

        List<String> orderSql = new ArrayList<>();
        directions.forEach((column, direction) -> {
            String quoted = plan.quote(column);
            String expression = quoted + " " + direction.name();
            if (id.getColumnName().equals(column)) {
                orderSql.add(expression);
            } else if (plan.type() == DBInfo.Type.POSTGRESQL) {
                orderSql.add(expression + " NULLS LAST");
            } else {
                orderSql.add("(" + quoted + " IS NULL) ASC");
                orderSql.add(expression);
            }
        });

        String projection = "*";
        if (fields != null) {
            var readColumns = fields.stream().map(FieldMeta::getColumnName).collect(
                    Collectors.toCollection(LinkedHashSet::new));
            readColumns.addAll(directions.keySet());
            projection = readColumns.stream().map(plan::quote).collect(Collectors.joining(", "));
        }

        Map<String, Object> params = new HashMap<>(plan.filter().getParams());
        params.put("seek_limit", (long) limit + 1);
        String condition = plan.filter().getSql();
        if (after != null) {
            condition = SingleTableReadPlan.and(condition, seekCondition(plan, after, params, id.getColumnName()));
        }
        List<Map<String, Object>> rows = operations.query(plan.selectFrom(projection) + SingleTableReadPlan.where(condition)
                + SingleTableReadPlan.orderBy(orderSql) + " LIMIT :seek_limit", params);
        boolean hasMore = rows.size() > limit;
        List<Map<String, Object>> selected = hasMore ? rows.subList(0, limit) : rows;
        SeekCursor next = selected.isEmpty() ? null : new SeekCursor(plan.table(), order,
                order.stream().map(item -> SingleTableReadPlan.columnValue(selected.getLast(), item.column())).toList());
        return new CursorPage<>(selected.stream().map(mapper).toList(), next, hasMore);
    }

    private static String seekCondition(SingleTableReadPlan plan, SeekCursor cursor, Map<String, Object> params,
                                        String idColumn) {
        List<String> alternatives = new ArrayList<>();
        List<String> prefix = new ArrayList<>();
        for (int i = 0; i < cursor.order().size(); i++) {
            SeekCursor.Order item = cursor.order().get(i);
            String column = plan.quote(item.column());
            String bind = "seek_" + i;
            Object value = cursor.values().get(i);
            if (value == null) {
                prefix.add(column + " IS NULL");
                continue;
            }

            String comparison = column + (item.direction() == SortDirection.ASC ? " > :" : " < :") + bind;
            if (!idColumn.equals(item.column())) {
                comparison = "(" + comparison + " OR " + column + " IS NULL)";
            }
            String earlierEqual = prefix.isEmpty() ? "" : String.join(" AND ", prefix) + " AND ";
            alternatives.add("(" + earlierEqual + comparison + ")");
            prefix.add(column + " = :" + bind);
            params.put(bind, value);
        }
        return "(" + String.join(" OR ", alternatives) + ")";
    }
}
