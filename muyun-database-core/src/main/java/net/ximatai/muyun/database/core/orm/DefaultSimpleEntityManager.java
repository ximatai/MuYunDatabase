package net.ximatai.muyun.database.core.orm;

import net.ximatai.muyun.database.core.IDatabaseOperations;
import net.ximatai.muyun.database.core.metadata.DBInfo;

import java.lang.invoke.MethodType;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.stream.Collectors;

public class DefaultSimpleEntityManager implements SimpleEntityManager {

    private final IDatabaseOperations<Object> operations;
    private final EntityMetaResolver metaResolver;
    private final UpsertStrategy upsertStrategy;
    private final CriteriaSqlCompiler criteriaCompiler;
    private final DatabaseValueConverter valueConverter;

    @SuppressWarnings("unchecked")
    public DefaultSimpleEntityManager(IDatabaseOperations<?> operations) {
        this(operations, UpsertStrategy.ATOMIC_PREFERRED);
    }

    public DefaultSimpleEntityManager(IDatabaseOperations<?> operations, EntityMetaResolver metaResolver) {
        this(operations, UpsertStrategy.ATOMIC_PREFERRED, metaResolver);
    }

    public DefaultSimpleEntityManager(IDatabaseOperations<?> operations,
                                      EntityMetaResolver metaResolver,
                                      DatabaseValueConverter valueConverter) {
        this(operations, UpsertStrategy.ATOMIC_PREFERRED, metaResolver, valueConverter);
    }

    @SuppressWarnings("unchecked")
    public DefaultSimpleEntityManager(IDatabaseOperations<?> operations, UpsertStrategy upsertStrategy) {
        this(operations, upsertStrategy, new EntityMetaResolver());
    }

    @SuppressWarnings("unchecked")
    public DefaultSimpleEntityManager(IDatabaseOperations<?> operations,
                                      UpsertStrategy upsertStrategy,
                                      EntityMetaResolver metaResolver) {
        this(operations, upsertStrategy, metaResolver, DatabaseValueConverter.DEFAULT);
    }

    @SuppressWarnings("unchecked")
    public DefaultSimpleEntityManager(IDatabaseOperations<?> operations,
                                      UpsertStrategy upsertStrategy,
                                      EntityMetaResolver metaResolver,
                                      DatabaseValueConverter valueConverter) {
        this.operations = (IDatabaseOperations<Object>) operations;
        this.metaResolver = Objects.requireNonNull(metaResolver, "metaResolver must not be null");
        this.upsertStrategy = upsertStrategy == null ? UpsertStrategy.ATOMIC_PREFERRED : upsertStrategy;
        this.valueConverter = valueConverter == null ? DatabaseValueConverter.DEFAULT : valueConverter;
        this.criteriaCompiler = new CriteriaSqlCompiler(this.valueConverter);
    }

    protected EntityMeta resolveMeta(Class<?> entityClass) {
        return metaResolver.resolve(entityClass);
    }

    @Override
    public <T> boolean ensureTable(Class<T> entityClass) {
        EntityMeta meta = resolveMeta(entityClass);
        return new SchemaManager(operations).ensureTable(meta.getTableWrapper());
    }

    @Override
    public <T> MigrationResult ensureTable(Class<T> entityClass, MigrationOptions options) {
        Objects.requireNonNull(entityClass, "entityClass must not be null");
        EntityMeta meta = resolveMeta(entityClass);
        return new SchemaManager(operations).ensureTable(meta.getTableWrapper(), options);
    }

    @Override
    @SuppressWarnings("unchecked")
    public <T, ID> ID insert(T entity) {
        Objects.requireNonNull(entity, "entity must not be null");

        EntityMeta meta = resolveMeta(entity.getClass());
        Object currentId = meta.getIdField().read(entity);

        Map<String, Object> body = EntityMapper.toMap(meta, entity, false, currentId != null, valueConverter);
        Object id = operations.insertItem(schema(meta), meta.getTableName(), body, meta.getIdColumnName());

        if (currentId == null && id != null) {
            meta.getIdField().write(entity, id);
            return (ID) id;
        }

        return (ID) currentId;
    }

    @Override
    public <T> int update(T entity) {
        return update(entity, NullUpdateStrategy.INCLUDE_NULLS);
    }

    @Override
    public <T> int update(T entity, NullUpdateStrategy strategy) {
        Objects.requireNonNull(entity, "entity must not be null");
        NullUpdateStrategy safeStrategy = strategy == null ? NullUpdateStrategy.INCLUDE_NULLS : strategy;

        EntityMeta meta = resolveMeta(entity.getClass());
        Object id = meta.getIdField().read(entity);
        if (id == null) {
            throw new OrmException(OrmException.Code.INVALID_ENTITY, "entity id must not be null");
        }

        boolean includeNull = safeStrategy == NullUpdateStrategy.INCLUDE_NULLS;
        Map<String, Object> body = EntityMapper.toMap(meta, entity, includeNull, false, valueConverter);
        body.put(meta.getIdColumnName(), id);

        return operations.updateItem(schema(meta), meta.getTableName(), body, meta.getIdColumnName());
    }

    @Override
    public <T> int update(T entity, Map<String, Object> conditions) {
        Objects.requireNonNull(entity, "entity must not be null");

        EntityMeta meta = resolveMeta(entity.getClass());
        Object id = meta.getIdField().read(entity);
        if (id == null) {
            throw new OrmException(OrmException.Code.INVALID_ENTITY, "entity id must not be null");
        }

        Map<String, Object> body = EntityMapper.toMap(meta, entity, true, false, valueConverter);
        Map<String, Object> where = new LinkedHashMap<>();
        if (conditions != null) {
            where.putAll(resolveConditionColumns(meta, conditions));
        }
        where.put(meta.getIdColumnName(), id);
        return operations.patchUpdateItemWhere(schema(meta), meta.getTableName(), body, where, meta.getIdColumnName());
    }

    @Override
    public <T> int upsert(T entity) {
        Objects.requireNonNull(entity, "entity must not be null");

        EntityMeta meta = resolveMeta(entity.getClass());
        Object id = meta.getIdField().read(entity);
        if (id == null) {
            throw new OrmException(OrmException.Code.INVALID_ENTITY, "entity id must not be null");
        }

        Map<String, Object> body = EntityMapper.toMap(meta, entity, true, true, valueConverter);
        return executeUpsert(schema(meta), meta.getTableName(), body, meta.getIdColumnName());
    }

    @Override
    public <T, ID> BatchWriteResult<ID> insertBatch(Class<T> entityType, List<? extends T> entities, int chunkSize) {
        return writeBatch(entityType, entities, chunkSize, BatchWriter.Operation.INSERT);
    }

    @Override
    public <T, ID> BatchWriteResult<ID> updateByIdBatch(Class<T> entityType, List<? extends T> entities, int chunkSize) {
        return writeBatch(entityType, entities, chunkSize, BatchWriter.Operation.UPDATE);
    }

    @Override
    public <T, ID> BatchWriteResult<ID> upsertBatch(Class<T> entityType, List<? extends T> entities, int chunkSize) {
        return writeBatch(entityType, entities, chunkSize, BatchWriter.Operation.UPSERT);
    }

    @SuppressWarnings("unchecked")
    private <T, ID> BatchWriteResult<ID> writeBatch(Class<T> entityType, List<? extends T> entities,
                                                    int chunkSize, BatchWriter.Operation operation) {
        EntityMeta meta = resolveMeta(entityType);
        Class<?> fieldType = meta.getIdField().getFieldType();
        Class<ID> keyType = (Class<ID>) MethodType.methodType(fieldType).wrap().returnType();
        return BatchWriter.write(operations, schema(meta), meta.getTableName(), meta.getIdColumnName(),
                keyType, entities, chunkSize, operation,
                entity -> EntityMapper.toMap(meta, entityType.cast(Objects.requireNonNull(entity, "batch entity")),
                        operation != BatchWriter.Operation.INSERT, true, valueConverter));
    }

    @Override
    public <T, ID> T findById(Class<T> entityClass, ID id) {
        Objects.requireNonNull(entityClass, "entityClass must not be null");

        EntityMeta meta = resolveMeta(entityClass);
        Map<String, Object> row = operations.getItem(schema(meta), meta.getTableName(), id, meta.getIdColumnName());
        return EntityMapper.fromMap(meta, row, entityClass, valueConverter);
    }

    @Override
    public <T, ID> int deleteById(Class<T> entityClass, ID id) {
        Objects.requireNonNull(entityClass, "entityClass must not be null");

        EntityMeta meta = resolveMeta(entityClass);
        return operations.deleteItem(schema(meta), meta.getTableName(), id, meta.getIdColumnName());
    }

    @Override
    public <T, ID> int deleteById(Class<T> entityClass, ID id, Map<String, Object> conditions) {
        Objects.requireNonNull(entityClass, "entityClass must not be null");

        EntityMeta meta = resolveMeta(entityClass);
        Map<String, Object> where = new LinkedHashMap<>();
        if (conditions != null) {
            where.putAll(resolveConditionColumns(meta, conditions));
        }
        where.put(meta.getIdColumnName(), id);
        return operations.deleteItemWhere(schema(meta), meta.getTableName(), where);
    }

    @Override
    public <T> List<T> findAll(Class<T> entityClass, PageRequest pageRequest) {
        return findAll(entityClass, pageRequest, new Sort[0]);
    }

    @Override
    public <T> List<T> findAll(Class<T> entityClass, PageRequest pageRequest, Sort... sorts) {
        Objects.requireNonNull(entityClass, "entityClass must not be null");
        Objects.requireNonNull(pageRequest, "pageRequest must not be null");

        EntityMeta meta = resolveMeta(entityClass);
        String schemaDotTable = SqlIdentifiers.qualified(schema(meta), meta.getTableName(), databaseType());

        StringBuilder sql = new StringBuilder("SELECT * FROM ")
                .append(schemaDotTable);
        appendOrderBy(sql, meta, sorts);
        sql.append(" LIMIT :limit OFFSET :offset");

        Map<String, Object> params = new HashMap<>();
        params.put("limit", pageRequest.getLimit());
        params.put("offset", pageRequest.getOffset());

        List<Map<String, Object>> rows = operations.query(sql.toString(), params);
        return rows.stream()
                .map(row -> EntityMapper.fromMap(meta, row, entityClass, valueConverter))
                .collect(Collectors.toList());
    }

    @Override
    public <T> PageResult<T> pageFindAll(Class<T> entityClass, PageRequest pageRequest) {
        return pageFindAll(entityClass, pageRequest, new Sort[0]);
    }

    @Override
    public <T> PageResult<T> pageFindAll(Class<T> entityClass, PageRequest pageRequest, Sort... sorts) {
        Objects.requireNonNull(entityClass, "entityClass must not be null");
        Objects.requireNonNull(pageRequest, "pageRequest must not be null");

        EntityMeta meta = resolveMeta(entityClass);
        long total = countTotal(meta, null, Map.of());
        List<T> records = findAll(entityClass, pageRequest, sorts);
        return PageResult.of(records, total, pageRequest);
    }

    @Override
    public <T> List<T> query(Class<T> entityClass, Criteria criteria, PageRequest pageRequest) {
        return query(entityClass, criteria, pageRequest, new Sort[0]);
    }

    @Override
    public <T> List<T> query(Class<T> entityClass, Criteria criteria, PageRequest pageRequest, Sort... sorts) {
        Objects.requireNonNull(entityClass, "entityClass must not be null");
        Objects.requireNonNull(criteria, "criteria must not be null");
        Objects.requireNonNull(pageRequest, "pageRequest must not be null");

        EntityMeta meta = resolveMeta(entityClass);
        CompiledCriteria compiled = criteriaCompiler.compile(criteria, meta, databaseType());

        StringBuilder sql = new StringBuilder("SELECT * FROM ")
                .append(SqlIdentifiers.qualified(schema(meta), meta.getTableName(), databaseType()));
        if (!compiled.getSql().isEmpty()) {
            sql.append(" WHERE ").append(compiled.getSql());
        }

        appendOrderBy(sql, meta, sorts);
        sql.append(" LIMIT :limit OFFSET :offset");

        Map<String, Object> params = new HashMap<>(compiled.getParams());
        params.put("limit", pageRequest.getLimit());
        params.put("offset", pageRequest.getOffset());

        List<Map<String, Object>> rows = operations.query(sql.toString(), params);
        return rows.stream()
                .map(row -> EntityMapper.fromMap(meta, row, entityClass, valueConverter))
                .collect(Collectors.toList());
    }

    @Override
    public <T> List<T> list(Class<T> entityClass, Criteria criteria, Sort... sorts) {
        Objects.requireNonNull(entityClass, "entityClass must not be null");
        Objects.requireNonNull(criteria, "criteria must not be null");

        EntityMeta meta = resolveMeta(entityClass);
        CompiledCriteria compiled = criteriaCompiler.compile(criteria, meta, databaseType());

        StringBuilder sql = new StringBuilder("SELECT * FROM ")
                .append(SqlIdentifiers.qualified(schema(meta), meta.getTableName(), databaseType()));
        if (!compiled.getSql().isEmpty()) {
            sql.append(" WHERE ").append(compiled.getSql());
        }

        appendOrderBy(sql, meta, sorts);

        List<Map<String, Object>> rows = operations.query(sql.toString(), compiled.getParams());
        return rows.stream()
                .map(row -> EntityMapper.fromMap(meta, row, entityClass, valueConverter))
                .collect(Collectors.toList());
    }

    @Override
    public <T> PageResult<T> pageQuery(Class<T> entityClass, Criteria criteria, PageRequest pageRequest) {
        return pageQuery(entityClass, criteria, pageRequest, new Sort[0]);
    }

    @Override
    public <T> PageResult<T> pageQuery(Class<T> entityClass, Criteria criteria, PageRequest pageRequest, Sort... sorts) {
        Objects.requireNonNull(entityClass, "entityClass must not be null");
        Objects.requireNonNull(criteria, "criteria must not be null");
        Objects.requireNonNull(pageRequest, "pageRequest must not be null");

        EntityMeta meta = resolveMeta(entityClass);
        CompiledCriteria compiled = criteriaCompiler.compile(criteria, meta, databaseType());
        long total = countTotal(meta, compiled.getSql(), compiled.getParams());
        List<T> records = query(entityClass, criteria, pageRequest, sorts);
        return PageResult.of(records, total, pageRequest);
    }

    @Override
    public <T> long count(Class<T> entityClass, Criteria criteria) {
        Objects.requireNonNull(entityClass, "entityClass must not be null");
        Objects.requireNonNull(criteria, "criteria must not be null");

        EntityMeta meta = resolveMeta(entityClass);
        if (criteria.isEmpty()) {
            return countTotal(meta, null, Map.of());
        }
        CompiledCriteria compiled = criteriaCompiler.compile(criteria, meta, databaseType());
        return countTotal(meta, compiled.getSql(), compiled.getParams());
    }

    @Override
    public <T, ID> boolean exists(Class<T> entityClass, ID id) {
        Objects.requireNonNull(entityClass, "entityClass must not be null");
        Objects.requireNonNull(id, "id must not be null");

        EntityMeta meta = resolveMeta(entityClass);
        String schemaDotTable = SqlIdentifiers.qualified(schema(meta), meta.getTableName(), databaseType());
        String pkColumn = SqlIdentifiers.quote(meta.getIdColumnName(), databaseType());
        String sql = "SELECT 1 FROM " + schemaDotTable + " WHERE " + pkColumn + " = :id LIMIT 1";
        Map<String, Object> row = operations.row(sql, Map.of("id", id));
        return row != null && !row.isEmpty();
    }

    private String schema(EntityMeta meta) {
        if (meta.getSchema() != null && !meta.getSchema().isBlank()) {
            return meta.getSchema();
        }
        return operations.getDefaultSchemaName();
    }

    private long countTotal(EntityMeta meta, String whereSql, Map<String, Object> params) {
        String schemaDotTable = SqlIdentifiers.qualified(schema(meta), meta.getTableName(), databaseType());
        StringBuilder sql = new StringBuilder("SELECT COUNT(*) AS total_count FROM ").append(schemaDotTable);
        if (whereSql != null && !whereSql.isBlank()) {
            sql.append(" WHERE ").append(whereSql);
        }
        Map<String, Object> row = operations.row(sql.toString(), params == null ? Map.of() : params);
        Long count = CountValueResolver.resolve(row);
        return count == null ? 0L : count;
    }

    private void appendOrderBy(StringBuilder sql, EntityMeta meta, Sort... sorts) {
        if (sorts == null || sorts.length == 0) {
            return;
        }

        List<String> parts = new ArrayList<>();
        for (Sort sort : sorts) {
            if (sort == null) {
                continue;
            }
            String columnName = meta.resolveColumnName(sort.getField());
            if (columnName == null || !SqlIdentifiers.isSafe(columnName)) {
                throw new OrmException(OrmException.Code.INVALID_CRITERIA, "Unknown or unsafe sort field: " + sort.getField());
            }
            parts.add(SqlIdentifiers.quote(columnName, databaseType()) + " " + sort.getDirection().name());
        }

        if (!parts.isEmpty()) {
            sql.append(" ORDER BY ").append(String.join(", ", parts));
        }
    }

    private DBInfo.Type databaseType() {
        return operations.getDBInfo().getDatabaseType();
    }

    private Map<String, Object> resolveConditionColumns(EntityMeta meta, Map<String, Object> conditions) {
        Map<String, Object> resolved = new LinkedHashMap<>();
        for (Map.Entry<String, Object> entry : conditions.entrySet()) {
            EntityFieldMeta fieldMeta = resolveConditionField(meta, entry.getKey());
            if (fieldMeta == null || !SqlIdentifiers.isSafe(fieldMeta.getColumnName())) {
                throw new OrmException(OrmException.Code.INVALID_CRITERIA, "Unknown or unsafe condition field: " + entry.getKey());
            }
            resolved.put(
                    fieldMeta.getColumnName(),
                    FieldValueCodec.toDatabaseValue(fieldMeta, entry.getValue(), valueConverter)
            );
        }
        return resolved;
    }

    private EntityFieldMeta resolveConditionField(EntityMeta meta, String fieldOrColumn) {
        EntityFieldMeta byField = meta.findByFieldName(fieldOrColumn);
        if (byField != null) {
            return byField;
        }
        return meta.findByColumnName(fieldOrColumn);
    }

    int executeUpsertForTest(String schema, String tableName, Map<String, Object> body) {
        return executeUpsert(schema, tableName, body, operations.getPKName());
    }

    private int executeUpsert(String schema, String tableName, Map<String, Object> body, String pkName) {
        if (upsertStrategy == UpsertStrategy.LEGACY_ONLY) {
            return operations.legacyUpsertItem(schema, tableName, body, pkName);
        }

        if (!operations.supportsAtomicUpsert()) {
            if (upsertStrategy == UpsertStrategy.ATOMIC_ONLY) {
                throw new OrmException(OrmException.Code.INVALID_MAPPING, "Atomic upsert is not supported by current database operations");
            }
            return operations.upsertItem(schema, tableName, body, pkName);
        }

        return operations.atomicUpsertItem(schema, tableName, body, pkName);
    }
}
