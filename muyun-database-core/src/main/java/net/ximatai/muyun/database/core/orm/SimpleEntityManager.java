package net.ximatai.muyun.database.core.orm;

import java.util.Collection;
import java.util.List;
import java.util.Map;

public interface SimpleEntityManager {

    <T> boolean ensureTable(Class<T> entityClass);

    default <T> MigrationResult ensureTable(Class<T> entityClass, MigrationOptions options) {
        boolean changed = ensureTable(entityClass);
        return new MigrationResult(changed, options != null && options.isDryRun(), false, List.of());
    }

    <T, ID> ID insert(T entity);

    <T> int update(T entity);

    default <T> int update(T entity, NullUpdateStrategy strategy) {
        return update(entity);
    }

    <T> int update(T entity, Map<String, Object> conditions);

    <T> int upsert(T entity);

    default <T, ID> BatchWriteResult<ID> insertBatch(Class<T> entityType, List<? extends T> entities, int chunkSize) {
        throw new UnsupportedOperationException("Mapped batch writes are not supported");
    }

    default <T, ID> BatchWriteResult<ID> updateByIdBatch(Class<T> entityType, List<? extends T> entities, int chunkSize) {
        throw new UnsupportedOperationException("Mapped batch writes are not supported");
    }

    default <T, ID> BatchWriteResult<ID> upsertBatch(Class<T> entityType, List<? extends T> entities, int chunkSize) {
        throw new UnsupportedOperationException("Mapped batch writes are not supported");
    }

    <T, ID> T findById(Class<T> entityClass, ID id);

    <T, ID> int deleteById(Class<T> entityClass, ID id);

    <T, ID> int deleteById(Class<T> entityClass, ID id, Map<String, Object> conditions);

    <T> List<T> findAll(Class<T> entityClass, PageRequest pageRequest);

    default <T> List<T> findAll(Class<T> entityClass, PageRequest pageRequest, Sort... sorts) {
        return findAll(entityClass, pageRequest);
    }

    default <T> PageResult<T> pageFindAll(Class<T> entityClass, PageRequest pageRequest) {
        List<T> records = findAll(entityClass, pageRequest);
        return PageResult.unknownTotal(records, pageRequest);
    }

    default <T> PageResult<T> pageFindAll(Class<T> entityClass, PageRequest pageRequest, Sort... sorts) {
        List<T> records = findAll(entityClass, pageRequest, sorts);
        return PageResult.unknownTotal(records, pageRequest);
    }

    <T> List<T> query(Class<T> entityClass, Criteria criteria, PageRequest pageRequest);

    default <T> List<T> query(Class<T> entityClass, Criteria criteria, PageRequest pageRequest, Sort... sorts) {
        return query(entityClass, criteria, pageRequest);
    }

    default <T> List<T> list(Class<T> entityClass, Criteria criteria, Sort... sorts) {
        throw new UnsupportedOperationException("unpaged list is not supported by this SimpleEntityManager implementation");
    }

    default <T> PageResult<T> pageQuery(Class<T> entityClass, Criteria criteria, PageRequest pageRequest) {
        List<T> records = query(entityClass, criteria, pageRequest);
        return PageResult.unknownTotal(records, pageRequest);
    }

    default <T> PageResult<T> pageQuery(Class<T> entityClass, Criteria criteria, PageRequest pageRequest, Sort... sorts) {
        List<T> records = query(entityClass, criteria, pageRequest, sorts);
        return PageResult.unknownTotal(records, pageRequest);
    }

    <T> long count(Class<T> entityClass, Criteria criteria);

    default <T> List<Map<String, Object>> queryFields(Class<T> entityClass, List<String> fields,
                                                      Criteria criteria, PageRequest page, Sort... sorts) {
        throw new UnsupportedOperationException("Field projection is not supported");
    }

    default <T> CursorPage<T> seek(Class<T> entityClass, Criteria criteria, int limit,
                                   SeekCursor after, Sort... sorts) {
        throw new UnsupportedOperationException("Seek is not supported");
    }

    default <T> CursorPage<Map<String, Object>> seekFields(Class<T> entityClass, List<String> fields,
                                                           Criteria criteria, int limit, SeekCursor after, Sort... sorts) {
        throw new UnsupportedOperationException("Field projection with seek is not supported");
    }

    default <T, K> Map<K, T> findByKeys(Class<T> entityClass, String keyField, Collection<K> keys,
                                       Criteria criteria, int chunkSize) {
        throw new UnsupportedOperationException("Batch lookup is not supported");
    }

    default <T, K> Map<K, Map<String, Object>> findFieldsByKeys(Class<T> entityClass, String keyField,
                                                              Collection<K> keys, List<String> fields,
                                                              Criteria criteria, int chunkSize) {
        throw new UnsupportedOperationException("Batch field lookup is not supported");
    }

    default <T, K> Map<K, List<T>> groupByKeys(Class<T> entityClass, String keyField, Collection<K> keys,
                                              Criteria criteria, int chunkSize) {
        throw new UnsupportedOperationException("Batch grouping is not supported");
    }

    default <T, K> Map<K, List<Map<String, Object>>> groupFieldsByKeys(Class<T> entityClass, String keyField,
                                                                     Collection<K> keys, List<String> fields,
                                                                     Criteria criteria, int chunkSize) {
        throw new UnsupportedOperationException("Batch field grouping is not supported");
    }

    default <T> AggregateResult aggregateResult(Class<T> entityClass, Criteria criteria, AggregateQuery query) {
        throw new UnsupportedOperationException("Aggregation is not supported");
    }

    default <T> PageResult<AggregateRow> pageAggregate(Class<T> entityClass, Criteria criteria,
                                                       AggregateQuery query, PageRequest page) {
        throw new UnsupportedOperationException("Aggregate pagination is not supported");
    }

    <T, ID> boolean exists(Class<T> entityClass, ID id);
}
