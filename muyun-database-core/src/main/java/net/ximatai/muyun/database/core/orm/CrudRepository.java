package net.ximatai.muyun.database.core.orm;

import java.util.List;

public interface CrudRepository<T, ID> {

    ID insert(T entity);

    int update(T entity);

    default int update(T entity, NullUpdateStrategy strategy) {
        return update(entity);
    }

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

    int deleteById(ID id);

    T findById(ID id);

    List<T> findAll(PageRequest pageRequest);

    default List<T> findAll(PageRequest pageRequest, Sort... sorts) {
        return findAll(pageRequest);
    }

    PageResult<T> pageFindAll(PageRequest pageRequest, Sort... sorts);

    List<T> query(Criteria criteria, PageRequest pageRequest);

    default List<T> query(Criteria criteria, PageRequest pageRequest, Sort... sorts) {
        return query(criteria, pageRequest);
    }

    List<T> list(Criteria criteria, Sort... sorts);

    PageResult<T> pageQuery(Criteria criteria, PageRequest pageRequest, Sort... sorts);
}
