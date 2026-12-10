package net.ximatai.muyun.database.core.orm;

import net.ximatai.muyun.database.core.IDatabaseOperations;
import net.ximatai.muyun.database.core.metadata.DBInfo;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.function.Function;
import java.util.stream.Collectors;

final class BatchKeyRead {
    private BatchKeyRead() {
    }

    static <K, T> Map<K, List<T>> execute(IDatabaseOperations<?> operations, SingleTableReadPlan plan,
                                         TableMeta metadata, FieldMeta keyField, Collection<K> keys,
                                         List<FieldMeta> fields, int chunkSize, boolean grouped,
                                         DatabaseValueConverter converter, Function<Map<String, Object>, T> mapper) {
        if (chunkSize <= 0) {
            throw new IllegalArgumentException("batch chunk size must be > 0");
        }
        Objects.requireNonNull(keys, "keys must not be null");
        if (!SingleTableReadPlan.supportsKey(keyField)) {
            throw new OrmException(OrmException.Code.INVALID_CRITERIA, "Unsupported batch field type: " + keyField.getColumnType());
        }
        FieldMeta id = metadata.getIdField();
        if (grouped && id == null) {
            throw new OrmException(OrmException.Code.INVALID_MAPPING, "Batch grouping requires a mapped primary key");
        }
        var distinct = new LinkedHashSet<>(keys);
        Map<K, List<T>> result = new LinkedHashMap<>();
        List<Object> values = new ArrayList<>(distinct.size());
        for (K key : distinct) {
            if (key == null) {
                throw new IllegalArgumentException("batch key must not be null");
            }
            Object value = FieldValueCodec.toDatabaseValue(keyField, key, converter);
            if (value == null) {
                throw new IllegalArgumentException("converted batch key must not be null");
            }
            values.add(value);
            result.put(key, new ArrayList<>());
        }

        var readColumns = (fields == null ? metadata.getFields() : fields).stream().map(FieldMeta::getColumnName)
                .collect(Collectors.toCollection(LinkedHashSet::new));
        if (grouped) {
            readColumns.add(id.getColumnName());
        }
        String projection = readColumns.stream().map(plan::quote).collect(Collectors.joining(", "));
        var columnLabels = readColumns.stream().map(column -> column.toLowerCase(Locale.ROOT)).collect(Collectors.toSet());
        String position = "_muyun_batch_position";
        while (columnLabels.contains(position)) {
            position += "_";
        }

        String keyColumn = plan.quote(keyField.getColumnName());
        List<K> orderedKeys = new ArrayList<>(result.keySet());
        for (int start = 0; start < values.size(); ) {
            int end = start + Math.min(chunkSize, values.size() - start);
            Map<String, Object> params = new HashMap<>(plan.filter().getParams());
            List<String> predicates = new ArrayList<>(end - start);
            List<String> matches = new ArrayList<>(end - start);
            for (int i = start; i < end; i++) {
                String bind = "batch_" + (i - start);
                String predicate = keyColumn + " = :" + bind;
                predicates.add(predicate);
                matches.add("CASE WHEN " + predicate + " THEN " + i + " END");
                params.put(bind, values.get(i));
            }

            // Keep comparisons between the column and each bind so its type and collation apply to every key.
            // More than one caller key can match the same row under database equality.
            String cases = String.join(", ", matches);
            String positions = plan.type() == DBInfo.Type.POSTGRESQL
                    ? "ARRAY_TO_STRING(ARRAY[" + cases + "], ',')"
                    : "CONCAT_WS(',', " + cases + ")";
            String condition = SingleTableReadPlan.and(plan.filter().getSql(),
                    "(" + String.join(" OR ", predicates) + ")");
            String sql = plan.selectFrom(projection + ", " + positions + " AS " + plan.quote(position))
                    + SingleTableReadPlan.where(condition);
            if (grouped) {
                sql += " ORDER BY " + plan.quote(id.getColumnName());
            }
            for (Map<String, Object> row : operations.query(sql, params)) {
                String indexes = (String) SingleTableReadPlan.columnValue(row, position);
                for (String index : indexes.split(",")) {
                    result.get(orderedKeys.get(Integer.parseInt(index))).add(mapper.apply(row));
                }
            }
            start = end;
        }
        result.replaceAll((key, matches) -> List.copyOf(matches));
        return result;
    }

    static <K, T> Map<K, T> unique(Map<K, List<T>> grouped) {
        Map<K, T> result = new LinkedHashMap<>();
        grouped.forEach((key, matches) -> {
            if (matches.size() > 1) {
                throw new OrmException(OrmException.Code.INVALID_CRITERIA, "Batch lookup key matched multiple rows");
            }
            if (!matches.isEmpty()) {
                result.put(key, matches.getFirst());
            }
        });
        return result;
    }
}
