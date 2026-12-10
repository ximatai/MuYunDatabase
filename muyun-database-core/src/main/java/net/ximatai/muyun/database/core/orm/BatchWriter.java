package net.ximatai.muyun.database.core.orm;

import net.ximatai.muyun.database.core.IDatabaseOperations;
import net.ximatai.muyun.database.core.metadata.DBInfo;
import net.ximatai.muyun.database.core.metadata.DBTable;
import net.ximatai.muyun.database.core.sql.SqlPlanBuilder;

import java.sql.Statement;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;
import java.util.function.Function;

final class BatchWriter {

    enum Operation { INSERT, UPDATE, UPSERT }

    private BatchWriter() {
    }

    static <T, ID> BatchWriteResult<ID> write(IDatabaseOperations<?> operations,
                                              String schema,
                                              String tableName,
                                              String pkName,
                                              Class<ID> keyType,
                                              List<? extends T> input,
                                              int chunkSize,
                                              Operation operation,
                                              Function<T, Map<String, Object>> mapper,
                                              Function<Object, ID> explicitKeyMapper) {
        Objects.requireNonNull(input, "batch input");
        if (chunkSize <= 0) {
            throw new IllegalArgumentException("chunkSize must be positive");
        }
        if (input.isEmpty()) {
            return new BatchWriteResult<>(List.of());
        }
        List<T> rows = new ArrayList<>(input);
        // An existing transaction supplies its own metadata. A standalone batch
        // can reuse committed metadata before it starts its write transaction.
        DBTable resolved = operations.resolveTable(schema, tableName);
        DBInfo.Type dialect = operations.getDBInfo().getDatabaseType();
        var primaryKey = resolved.getPrimaryKey();
        if (primaryKey == null || !primaryKey.columns().equals(List.of(pkName))) {
            throw new IllegalArgumentException("Batch writes require the mapped single-column primary key: " + pkName);
        }
        DBTable table = resolved.withColumnSnapshot();

        // Prepare values on the execution handle so JDBC arrays and other
        // connection-bound values belong to the executing transaction.
        return operations.inWriteBatch(tx -> {
            var keys = new HashSet<Object>();
            List<Plan<ID>> plans = new ArrayList<>(rows.size());
            for (int index = 0; index < rows.size(); index++) {
                try {
                    Map<String, Object> values = new TreeMap<>(mapper.apply(rows.get(index)));
                    if (!table.getColumnMap().keySet().containsAll(values.keySet())) {
                        throw new IllegalArgumentException("Batch includes a column absent from " + tableName);
                    }
                    if (values.get(pkName) == null) {
                        values.remove(pkName);
                    }
                    Map<String, Object> transformed = new TreeMap<>(tx.transformDataForDB(table, values));
                    Object databaseKey = transformed.get(pkName);
                    ID id = databaseKey == null ? null : Objects.requireNonNull(
                            explicitKeyMapper.apply(values.get(pkName)), "Mapped primary key");
                    if (databaseKey == null && operation != Operation.INSERT) {
                        throw new IllegalArgumentException("The primary key value must not be null");
                    }
                    if (databaseKey != null && !keys.add(databaseKey)) {
                        throw new IllegalArgumentException("Duplicate primary key in batch");
                    }

                    SqlPlanBuilder.PreparedSql sql = switch (operation) {
                        case INSERT -> prepareInsert(schema, table, transformed, dialect);
                        case UPDATE -> SqlPlanBuilder.preparePatchUpdateSql(schema, tableName, transformed,
                                Map.of(pkName, databaseKey), table.getColumnMap(), pkName, dialect);
                        case UPSERT -> SqlPlanBuilder.prepareAtomicUpsertSql(schema, tableName,
                                List.copyOf(transformed.keySet()), pkName, transformed, dialect);
                    };
                    plans.add(new Plan<>(sql, id, operation == Operation.INSERT && id == null));
                } catch (RuntimeException ex) {
                    throw new BatchWriteException(index, index + 1, ex);
                }
            }
            return execute(tx, pkName, keyType, plans, chunkSize);
        });
    }

    private static SqlPlanBuilder.PreparedSql prepareInsert(String schema, DBTable table,
                                                             Map<String, Object> values, DBInfo.Type dialect) {
        if (values.isEmpty()) {
            String target = SqlIdentifiers.qualified(schema, table.getName(), dialect);
            String defaults = dialect == DBInfo.Type.MYSQL ? " () values ()" : " default values";
            return new SqlPlanBuilder.PreparedSql("insert into " + target + defaults, Map.of());
        }
        var plan = SqlPlanBuilder.prepareInsertPlan(schema, table.getName(), values, table.getColumnMap(), dialect);
        return new SqlPlanBuilder.PreparedSql(plan.sql(), SqlPlanBuilder.toBindMap(values, plan.columns(), plan.bindNames()));
    }

    private static <ID> BatchWriteResult<ID> execute(IDatabaseOperations<?> operations,
                                                     String pkName,
                                                     Class<ID> keyType,
                                                     List<Plan<ID>> plans,
                                                     int chunkSize) {
        List<BatchWriteResult.Row<ID>> results = new ArrayList<>(plans.size());
        int from = 0;
        while (from < plans.size()) {
            Plan<ID> first = plans.get(from);
            int to = from + 1;
            while (to < plans.size() && to - from < chunkSize && first.sameShape(plans.get(to))) {
                to++;
            }
            try {
                var params = plans.subList(from, to).stream().map(plan -> plan.sql().params()).toList();
                var execution = operations.executeWriteBatch(first.sql().sql(), params,
                        first.generatedKey() ? pkName : null, keyType);
                int[] counts = execution.counts();
                List<ID> generated = execution.generatedKeys();
                if (counts.length != params.size() || (first.generatedKey() && generated.size() != counts.length)) {
                    throw new IllegalStateException("JDBC did not report one result per batch input");
                }
                for (int index = 0; index < counts.length; index++) {
                    if (counts[index] < 0 && counts[index] != Statement.SUCCESS_NO_INFO) {
                        throw new BatchWriteException(from + index, from + index + 1,
                                new IllegalStateException("JDBC reported batch entry failure: " + counts[index]));
                    }
                    ID id = first.generatedKey() ? generated.get(index) : plans.get(from + index).id();
                    if (id == null) {
                        throw new BatchWriteException(from + index, from + index + 1,
                                new IllegalStateException("JDBC returned an empty generated key"));
                    }
                    results.add(new BatchWriteResult.Row<>(id, counts[index]));
                }
            } catch (BatchWriteException ex) {
                throw ex;
            } catch (RuntimeException ex) {
                throw new BatchWriteException(from, to, ex);
            }
            from = to;
        }
        return new BatchWriteResult<>(results);
    }

    private record Plan<ID>(SqlPlanBuilder.PreparedSql sql, ID id, boolean generatedKey) {
        boolean sameShape(Plan<ID> other) {
            return generatedKey == other.generatedKey && sql.sql().equals(other.sql.sql());
        }
    }
}
