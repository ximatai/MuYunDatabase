package net.ximatai.muyun.database.core.orm;

import java.util.Collection;
import java.util.List;
import java.util.Map;

public interface EntityDao<T, ID> {

    boolean ensureTable();

    ID insert(T entity);

    int updateById(T entity);

    default int updateByIdAndCondition(T entity, Map<String, Object> conditions) {
        throw new UnsupportedOperationException("updateByIdAndCondition is not supported by this EntityDao implementation");
    }

    int deleteById(ID id);

    default int deleteByIdAndCondition(ID id, Map<String, Object> conditions) {
        throw new UnsupportedOperationException("deleteByIdAndCondition is not supported by this EntityDao implementation");
    }

    boolean existsById(ID id);

    T findById(ID id);

    List<T> query(Criteria criteria, PageRequest pageRequest, Sort... sorts);

    default List<T> list(Criteria criteria, PageRequest pageRequest, Sort... sorts) {
        return query(criteria, pageRequest, sorts);
    }

    default List<T> list(Criteria criteria, Sort... sorts) {
        throw new UnsupportedOperationException("unpaged list is not supported by this EntityDao implementation");
    }

    PageResult<T> pageQuery(Criteria criteria, PageRequest pageRequest, Sort... sorts);

    default PageResult<T> page(Criteria criteria, PageRequest pageRequest, Sort... sorts) {
        return pageQuery(criteria, pageRequest, sorts);
    }

    long count(Criteria criteria);

    int upsert(T entity);

    default BatchWriteResult<ID> insertBatch(List<? extends T> entities, int chunkSize) {
        throw new UnsupportedOperationException("Mapped batch writes are not supported");
    }

    default BatchWriteResult<ID> updateByIdBatch(List<? extends T> entities, int chunkSize) {
        throw new UnsupportedOperationException("Mapped batch writes are not supported");
    }

    default BatchWriteResult<ID> upsertBatch(List<? extends T> entities, int chunkSize) {
        throw new UnsupportedOperationException("Mapped batch writes are not supported");
    }

    default List<Map<String, Object>> queryFields(List<String> fields,
                                                      Criteria criteria, PageRequest page, Sort... sorts) {
        throw new UnsupportedOperationException("Field projection is not supported");
    }

    default CursorPage<T> seek(Criteria criteria, int limit,
                                   SeekCursor after, Sort... sorts) {
        throw new UnsupportedOperationException("Seek is not supported");
    }

    default CursorPage<Map<String, Object>> seekFields(List<String> fields,
                                                           Criteria criteria, int limit, SeekCursor after, Sort... sorts) {
        throw new UnsupportedOperationException("Field projection with seek is not supported");
    }

    default <K> Map<K, T> findByKeys(String keyField, Collection<K> keys,
                                       Criteria criteria, int chunkSize) {
        throw new UnsupportedOperationException("Batch lookup is not supported");
    }

    default <K> Map<K, Map<String, Object>> findFieldsByKeys(String keyField,
                                                              Collection<K> keys, List<String> fields,
                                                              Criteria criteria, int chunkSize) {
        throw new UnsupportedOperationException("Batch field lookup is not supported");
    }

    default <K> Map<K, List<T>> groupByKeys(String keyField, Collection<K> keys,
                                              Criteria criteria, int chunkSize) {
        throw new UnsupportedOperationException("Batch grouping is not supported");
    }

    default <K> Map<K, List<Map<String, Object>>> groupFieldsByKeys(String keyField,
                                                                     Collection<K> keys, List<String> fields,
                                                                     Criteria criteria, int chunkSize) {
        throw new UnsupportedOperationException("Batch field grouping is not supported");
    }

    default AggregateResult aggregateResult(Criteria criteria, AggregateQuery query) {
        throw new UnsupportedOperationException("Aggregation is not supported");
    }

    default PageResult<AggregateRow> pageAggregate(Criteria criteria,
                                                       AggregateQuery query, PageRequest page) {
        throw new UnsupportedOperationException("Aggregate pagination is not supported");
    }
}
