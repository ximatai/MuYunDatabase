package net.ximatai.muyun.database.core.orm;

import net.ximatai.muyun.database.core.IDatabaseOperations;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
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
        String position = "_muyun_batch_position";
        while (metadata.findByColumnName(position) != null) {
            position += "_";
        }

        List<K> orderedKeys = new ArrayList<>(result.keySet());
        for (int start = 0; start < values.size(); ) {
            int end = start + Math.min(chunkSize, values.size() - start);
            Map<String, Object> params = new HashMap<>(plan.filter().getParams());
            List<String> selects = new ArrayList<>(end - start);
            for (int i = start; i < end; i++) {
                String bind = "batch_" + (i - start);
                String predicate = plan.quote(keyField.getColumnName()) + " = :" + bind;
                String selection = projection + ", " + i + " AS " + position;
                selects.add(plan.selectFrom(selection)
                        + SingleTableReadPlan.where(SingleTableReadPlan.and(plan.filter().getSql(), predicate)));
                params.put(bind, values.get(i));
            }

            String sql = String.join(" UNION ALL ", selects);
            if (grouped) {
                sql += " ORDER BY " + position + ", " + plan.quote(id.getColumnName());
            }
            for (Map<String, Object> row : operations.query(sql, params)) {
                int index = ((Number) SingleTableReadPlan.columnValue(row, position)).intValue();
                result.get(orderedKeys.get(index)).add(mapper.apply(row));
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
