package net.ximatai.muyun.database.core.orm;

import net.ximatai.muyun.database.core.IDatabaseOperations;
import net.ximatai.muyun.database.core.metadata.DBInfo;

import java.util.Collection;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Function;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * Single-table Map gateway for runtime-defined records.
 * <p>
 * Use the {@link TableMeta} constructors or factory methods when runtime
 * fields need typed conversion, collection Criteria operators, or logical field
 * names in query results. The legacy {@link CriteriaColumnResolver}
 * constructors are kept for simple field-to-column Criteria resolution.
 */
public class RuntimeTableGateway {
    private final IDatabaseOperations<Object> operations;
    private final String schema;
    private final String tableName;
    private final TableMeta tableMeta;
    private final CriteriaColumnResolver columnResolver;
    private final RuntimeColumnMapper columnMapper;
    private final DatabaseValueConverter valueConverter;
    private final CriteriaSqlCompiler criteriaCompiler;

    @SuppressWarnings("unchecked")
    public RuntimeTableGateway(IDatabaseOperations<?> operations,
                               String schema,
                               String tableName,
                               CriteriaColumnResolver columnResolver) {
        this(operations, schema, tableName, columnResolver, DatabaseValueConverter.DEFAULT);
    }

    @SuppressWarnings("unchecked")
    public RuntimeTableGateway(IDatabaseOperations<?> operations,
                               String schema,
                               String tableName,
                               CriteriaColumnResolver columnResolver,
                               DatabaseValueConverter valueConverter) {
        this.operations = (IDatabaseOperations<Object>) Objects.requireNonNull(operations, "operations must not be null");
        this.schema = schema == null || schema.isBlank() ? operations.getDefaultSchemaName() : requireIdentifier(schema, "schema");
        this.tableName = requireIdentifier(tableName, "tableName");
        this.tableMeta = null;
        this.columnResolver = Objects.requireNonNull(columnResolver, "columnResolver must not be null");
        this.columnMapper = columnResolver instanceof RuntimeColumnMapper mapper ? mapper : null;
        this.valueConverter = valueConverter == null ? DatabaseValueConverter.DEFAULT : valueConverter;
        this.criteriaCompiler = new CriteriaSqlCompiler(this.valueConverter);
    }

    @SuppressWarnings("unchecked")
    public RuntimeTableGateway(IDatabaseOperations<?> operations,
                               TableMeta tableMeta) {
        this(operations, tableMeta, DatabaseValueConverter.DEFAULT);
    }

    @SuppressWarnings("unchecked")
    public RuntimeTableGateway(IDatabaseOperations<?> operations,
                               TableMeta tableMeta,
                               DatabaseValueConverter valueConverter) {
        this.operations = (IDatabaseOperations<Object>) Objects.requireNonNull(operations, "operations must not be null");
        this.tableMeta = Objects.requireNonNull(tableMeta, "tableMeta must not be null");
        this.schema = tableMeta.getSchema() == null || tableMeta.getSchema().isBlank()
                ? operations.getDefaultSchemaName()
                : requireIdentifier(tableMeta.getSchema(), "schema");
        this.tableName = requireIdentifier(tableMeta.getTableName(), "tableName");
        this.columnResolver = tableMeta;
        this.columnMapper = tableMeta;
        this.valueConverter = valueConverter == null ? DatabaseValueConverter.DEFAULT : valueConverter;
        this.criteriaCompiler = new CriteriaSqlCompiler(this.valueConverter);
    }

    public static RuntimeTableGateway of(IDatabaseOperations<?> operations,
                                         TableMeta tableMeta,
                                         DatabaseValueConverter valueConverter) {
        return new RuntimeTableGateway(operations, tableMeta, valueConverter);
    }

    public static RuntimeTableGateway of(IDatabaseOperations<?> operations,
                                         TableMeta tableMeta) {
        return new RuntimeTableGateway(operations, tableMeta);
    }

    public Object insert(Map<String, Object> values) {
        Map<String, Object> columns = toColumnMap(values, OrmException.Code.INVALID_ENTITY);
        if (columns.isEmpty()) {
            throw new OrmException(OrmException.Code.INVALID_ENTITY, "runtime table insert values must not be empty");
        }
        return operations.insertItem(schema, tableName, columns, primaryKeyColumnName());
    }

    public BatchWriteResult<Object> insertBatch(List<? extends Map<String, Object>> rows, int chunkSize) {
        return writeBatch(rows, chunkSize, BatchWriter.Operation.INSERT);
    }

    public BatchWriteResult<Object> updateByIdBatch(List<? extends Map<String, Object>> rows, int chunkSize) {
        return writeBatch(rows, chunkSize, BatchWriter.Operation.UPDATE);
    }

    public BatchWriteResult<Object> upsertBatch(List<? extends Map<String, Object>> rows, int chunkSize) {
        return writeBatch(rows, chunkSize, BatchWriter.Operation.UPSERT);
    }

    private BatchWriteResult<Object> writeBatch(List<? extends Map<String, Object>> rows, int chunkSize,
                                                BatchWriter.Operation operation) {
        return BatchWriter.write(operations, schema, tableName, primaryKeyColumnName(), Object.class,
                rows, chunkSize, operation,
                row -> toColumnMap(Objects.requireNonNull(row, "batch row"), OrmException.Code.INVALID_ENTITY, true),
                Function.identity());
    }

    public List<Map<String, Object>> query(Criteria criteria, PageRequest pageRequest, Sort... sorts) {
        return toFieldRows(queryColumns(criteria, pageRequest, sorts));
    }

    public List<Map<String, Object>> queryColumns(Criteria criteria, PageRequest pageRequest, Sort... sorts) {
        return readPlan(criteria).query(operations, "*", Objects.requireNonNull(pageRequest, "pageRequest"), sorts);
    }

    /**
     * Reads only the selected logical fields from a metadata-backed table in one query.
     * Each row preserves the requested field order and includes selected null values.
     * Criteria and sorts may reference fields outside the projection. Scope filters, stable
     * ordering and the inclusion of the primary key are the caller's responsibility.
     *
     * @param fieldNames nonempty list of distinct logical names declared in the table metadata
     * @param criteria row filters, including any tenant or soft-delete filters needed by the caller
     * @param pageRequest offset and limit for the query
     * @param sorts optional ordering
     * @return projected rows keyed by logical field name
     * @throws OrmException if the gateway has no table metadata or a selection is invalid
     */
    public List<Map<String, Object>> queryFields(List<String> fieldNames, Criteria criteria,
                                                  PageRequest pageRequest, Sort... sorts) {
        List<FieldMeta> fields = projection(fieldNames);
        SingleTableReadPlan plan = readPlan(criteria);
        String selection = fields.stream()
                .map(FieldMeta::getColumnName)
                .map(plan::quote)
                .collect(Collectors.joining(", "));
        return plan.query(operations, selection, Objects.requireNonNull(pageRequest, "pageRequest"), sorts)
                .stream().map(row -> projectedRow(row, fields)).toList();
    }

    public CursorPage<Map<String, Object>> seek(Criteria criteria, int limit, SeekCursor after, Sort... sorts) {
        TableMeta metadata = requireReadMetadata("Seek");
        return SeekRead.execute(operations, readPlan(criteria), metadata, null, limit, after, sorts,
                this::toFieldMap);
    }

    public CursorPage<Map<String, Object>> seekFields(List<String> fieldNames, Criteria criteria, int limit,
                                                       SeekCursor after, Sort... sorts) {
        List<FieldMeta> fields = projection(fieldNames);
        return SeekRead.execute(operations, readPlan(criteria), tableMeta, fields, limit, after, sorts,
                row -> projectedRow(row, fields));
    }

    public <K> Map<K, Map<String, Object>> findByKeys(String keyField, Collection<K> keys,
                                                    Criteria criteria, int chunkSize) {
        return BatchKeyRead.unique(batchKeys(keyField, keys, null, criteria, chunkSize, false, this::mappedRow));
    }

    public <K> Map<K, Map<String, Object>> findFieldsByKeys(String keyField, Collection<K> keys,
                                                          List<String> fieldNames, Criteria criteria, int chunkSize) {
        List<FieldMeta> fields = projection(fieldNames);
        return BatchKeyRead.unique(batchKeys(keyField, keys, fields, criteria, chunkSize, false,
                row -> projectedRow(row, fields)));
    }

    public <K> Map<K, List<Map<String, Object>>> groupByKeys(String keyField, Collection<K> keys,
                                                            Criteria criteria, int chunkSize) {
        return batchKeys(keyField, keys, null, criteria, chunkSize, true, this::mappedRow);
    }

    public <K> Map<K, List<Map<String, Object>>> groupFieldsByKeys(String keyField, Collection<K> keys,
                                                                  List<String> fieldNames, Criteria criteria, int chunkSize) {
        List<FieldMeta> fields = projection(fieldNames);
        return batchKeys(keyField, keys, fields, criteria, chunkSize, true, row -> projectedRow(row, fields));
    }

    <K, T> Map<K, List<T>> batchKeys(String keyField, Collection<K> keys, List<FieldMeta> fields,
                                     Criteria criteria, int chunkSize, boolean grouped,
                                     Function<Map<String, Object>, T> mapper) {
        TableMeta metadata = requireReadMetadata("Batch keys");
        SingleTableReadPlan plan = readPlan(criteria);
        FieldMeta key = metadata.findByColumnName(plan.resolveColumn(keyField));
        return BatchKeyRead.execute(operations, plan, metadata, key, keys, fields, chunkSize, grouped,
                valueConverter, mapper);
    }

    private Map<String, Object> mappedRow(Map<String, Object> row) {
        return projectedRow(row, tableMeta.getFields());
    }

    private List<FieldMeta> projection(List<String> fieldNames) {
        TableMeta metadata = requireReadMetadata("Field projection");
        if (fieldNames == null || fieldNames.isEmpty()) {
            throw new OrmException(OrmException.Code.INVALID_CRITERIA, "Field projection must not be empty");
        }
        var selected = new HashSet<String>();
        return fieldNames.stream().map(name -> {
            FieldMeta field = metadata.findByFieldName(name);
            if (field == null) {
                throw new OrmException(OrmException.Code.INVALID_CRITERIA, "Unknown projection field: " + name);
            }
            if (!selected.add(name)) {
                throw new OrmException(OrmException.Code.INVALID_CRITERIA, "Duplicate projection field: " + name);
            }
            return field;
        }).toList();
    }

    private Map<String, Object> projectedRow(Map<String, Object> row, List<FieldMeta> fields) {
        Map<String, Object> result = new LinkedHashMap<>();
        for (FieldMeta field : fields) {
            Object value = SingleTableReadPlan.columnValue(row, field.getColumnName());
            result.put(field.getFieldName(), value == null ? null : fieldValue(value, field));
        }
        return result;
    }

    public List<Map<String, Object>> list(Criteria criteria, Sort... sorts) {
        return toFieldRows(listColumns(criteria, sorts));
    }

    public List<Map<String, Object>> listColumns(Criteria criteria, Sort... sorts) {
        return readPlan(criteria).query(operations, "*", null, sorts);
    }

    public PageResult<Map<String, Object>> pageQuery(Criteria criteria, PageRequest pageRequest, Sort... sorts) {
        PageResult<Map<String, Object>> page = pageQueryColumns(criteria, pageRequest, sorts);
        return PageResult.of(toFieldRows(page.getRecords()), page.getTotal(), pageRequest);
    }

    public PageResult<Map<String, Object>> pageQueryColumns(Criteria criteria, PageRequest pageRequest, Sort... sorts) {
        Objects.requireNonNull(pageRequest, "pageRequest must not be null");
        SingleTableReadPlan plan = readPlan(criteria);
        long total = plan.count(operations);
        return PageResult.of(plan.query(operations, "*", pageRequest, sorts), total, pageRequest);
    }

    /** Tests for a matching row. Empty criteria match any row. */
    public boolean exists(Criteria criteria) {
        return readPlan(criteria).exists(operations);
    }

    public long count(Criteria criteria) {
        return readPlan(criteria).count(operations);
    }

    /**
     * @deprecated Use {@link #aggregateResult(Criteria, AggregateQuery)} to retain the projection contract.
     */
    @Deprecated(since = "3.26.17", forRemoval = false)
    public List<Map<String, Object>> aggregate(Criteria criteria, AggregateQuery aggregateQuery) {
        return aggregateResult(criteria, aggregateQuery).rows().stream().map(AggregateRow::asMap).toList();
    }

    /** Runs a metadata-governed aggregate and returns its projection definition with the rows. */
    public AggregateResult aggregateResult(Criteria criteria, AggregateQuery aggregateQuery) {
        TableMeta metadata = requireReadMetadata("Runtime table aggregates");
        return new AggregateRead(readPlan(criteria), metadata, aggregateQuery, valueConverter).execute(operations);
    }

    /** Counts the groups that pass WHERE and HAVING, then reads the requested group page. */
    public PageResult<AggregateRow> pageAggregate(Criteria criteria, AggregateQuery aggregateQuery, PageRequest page) {
        TableMeta metadata = requireReadMetadata("Runtime table aggregates");
        return new AggregateRead(readPlan(criteria), metadata, aggregateQuery, valueConverter).page(operations, page);
    }

    private Object fieldValue(Object value, FieldMeta fieldMeta) {
        if (fieldMeta == null) {
            return value;
        }
        try {
            return FieldValueCodec.fromDatabaseValue(value, fieldMeta, valueConverter);
        } catch (OrmException ex) {
            throw ex;
        } catch (RuntimeException ex) {
            throw new OrmException(OrmException.Code.INVALID_ENTITY, ex.getMessage(), ex);
        }
    }

    public int patchWhere(Map<String, Object> patchValues, Map<String, Object> whereValues) {
        return operations.patchUpdateItemWhere(
                schema,
                tableName,
                toColumnMap(patchValues, OrmException.Code.INVALID_ENTITY),
                toColumnMap(whereValues, OrmException.Code.INVALID_CRITERIA),
                primaryKeyColumnName()
        );
    }

    public int deleteWhere(Map<String, Object> whereValues) {
        return operations.deleteItemWhere(schema, tableName, toColumnMap(whereValues, OrmException.Code.INVALID_CRITERIA));
    }

    private Map<String, Object> toColumnMap(Map<String, Object> values, OrmException.Code conversionErrorCode) {
        return toColumnMap(values, conversionErrorCode, false);
    }

    private Map<String, Object> toColumnMap(Map<String, Object> values, OrmException.Code conversionErrorCode,
                                            boolean rejectAliases) {
        Map<String, Object> columns = new LinkedHashMap<>();
        if (values == null || values.isEmpty()) {
            return columns;
        }
        values.forEach((field, value) -> {
            FieldMeta fieldMeta = resolveFieldMeta(field);
            String column = fieldMeta == null ? resolveColumn(field) : fieldMeta.getColumnName();
            if (rejectAliases && columns.containsKey(column)) {
                throw new OrmException(conversionErrorCode, "Multiple batch fields map to column: " + column);
            }
            Object databaseValue;
            try {
                databaseValue = fieldMeta == null
                        ? valueConverter.toDatabaseValue(value)
                        : FieldValueCodec.toDatabaseValue(fieldMeta, value, valueConverter);
            } catch (IllegalArgumentException ex) {
                throw new OrmException(conversionErrorCode, ex.getMessage(), ex);
            }
            columns.put(column, databaseValue);
        });
        return columns;
    }

    private List<Map<String, Object>> toFieldRows(List<Map<String, Object>> rows) {
        if (columnMapper == null) {
            return rows;
        }
        return rows.stream().map(this::toFieldMap).toList();
    }

    private Map<String, Object> toFieldMap(Map<String, Object> row) {
        Map<String, Object> fields = new LinkedHashMap<>();
        row.forEach((column, value) -> {
            FieldMeta fieldMeta = resolveFieldMetaByColumn(column);
            String fieldName = columnMapper.resolveFieldName(column);
            fields.put(fieldName, fieldValue(value, fieldMeta));
        });
        return fields;
    }

    private String resolveColumn(String fieldOrColumn) {
        if (fieldOrColumn == null || fieldOrColumn.isBlank()) {
            throw new OrmException(OrmException.Code.INVALID_CRITERIA, "Unknown or unsafe field: " + fieldOrColumn);
        }
        String column = columnResolver.resolveColumnName(fieldOrColumn);
        if (column == null || !SqlIdentifiers.isSafe(column)) {
            throw new OrmException(OrmException.Code.INVALID_CRITERIA, "Unknown or unsafe field: " + fieldOrColumn);
        }
        return column;
    }

    private FieldMeta resolveFieldMeta(String fieldOrColumn) {
        if (tableMeta == null) {
            return null;
        }
        FieldMeta byField = tableMeta.findByFieldName(fieldOrColumn);
        if (byField != null) {
            return byField;
        }
        return tableMeta.findByColumnName(fieldOrColumn);
    }

    private FieldMeta resolveFieldMetaByColumn(String columnName) {
        if (tableMeta == null) {
            return null;
        }
        return tableMeta.findByColumnName(columnName);
    }

    SingleTableReadPlan readPlan(Criteria criteria) {
        DBInfo.Type type = databaseType();
        return new SingleTableReadPlan(SqlIdentifiers.qualified(schema, tableName, type), type, columnResolver,
                tableMeta == null ? criteriaCompiler.compile(criteria, columnResolver, type)
                        : criteriaCompiler.compile(criteria, tableMeta, type));
    }

    private TableMeta requireReadMetadata(String operation) {
        if (tableMeta == null) {
            throw new OrmException(OrmException.Code.INVALID_MAPPING,
                    operation + " requires a TableMeta-backed RuntimeTableGateway");
        }
        return tableMeta;
    }

    private DBInfo.Type databaseType() {
        return operations.getDBInfo().getDatabaseType();
    }

    private String primaryKeyColumnName() {
        if (tableMeta == null || tableMeta.getIdField() == null) {
            return operations.getPKName();
        }
        return tableMeta.getIdField().getColumnName();
    }

    private static String requireIdentifier(String value, String name) {
        if (value == null || !SqlIdentifiers.isSafe(value)) {
            throw new OrmException(OrmException.Code.INVALID_MAPPING, "Invalid " + name + ": " + value);
        }
        return value;
    }
}
