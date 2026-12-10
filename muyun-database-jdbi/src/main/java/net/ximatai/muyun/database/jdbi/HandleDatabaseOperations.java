package net.ximatai.muyun.database.jdbi;

import net.ximatai.muyun.database.core.IDatabaseOperations;
import net.ximatai.muyun.database.core.IMetaDataLoader;
import net.ximatai.muyun.database.core.builder.TableWrapper;
import net.ximatai.muyun.database.core.metadata.DBInfo;
import org.jdbi.v3.core.Handle;
import org.jdbi.v3.core.mapper.RowMapper;
import org.jdbi.v3.core.statement.PreparedBatch;
import org.jdbi.v3.core.statement.Query;
import org.jdbi.v3.core.statement.SqlStatements;
import org.jdbi.v3.core.statement.Update;

import java.sql.Array;
import java.sql.SQLException;
import java.util.List;
import java.util.Map;
import java.util.function.BiFunction;
import java.util.function.Function;

class HandleDatabaseOperations<K> extends AbstractJdbiDatabaseOperations<K> {

    private final Handle handle;

    HandleDatabaseOperations(Handle handle, IMetaDataLoader metaDataLoader, Class<K> pkType, String pkName) {
        super(metaDataLoader, pkType, pkName);
        this.handle = handle;
    }

    public HandleDatabaseOperations<K> setRowMapper(RowMapper<Map<String, Object>> rowMapper) {
        setRowMapperInternal(rowMapper);
        return this;
    }

    @Override
    public String getDefaultSchemaName() {
        return metaDataLoader instanceof JdbiMetaDataLoader loader
                ? loader.getDefaultSchemaName(handle)
                : super.getDefaultSchemaName();
    }

    @Override
    public <R> R withFreshDBInfo(Function<DBInfo, R> callback) {
        if (metaDataLoader instanceof JdbiMetaDataLoader loader) {
            return loader.withFreshDBInfo(handle, callback);
        }
        return super.withFreshDBInfo(callback);
    }

    @Override
    public <R> R withFreshTableInfo(TableWrapper table, BiFunction<String, DBInfo, R> callback) {
        return withFreshTableInfo(handle, table, callback);
    }

    @Override
    public K insert(String sql, Map<String, Object> params) {
        return insert(sql, params, getPKName());
    }

    @Override
    public K insert(String sql, Map<String, Object> params, String pkName) {
        return handle.createUpdate(sql)
                .bindMap(params)
                .executeAndReturnGeneratedKeys(pkName)
                .mapTo(pkType)
                .one();
    }

    @Override
    public K insertWithPK(String sql, Map<String, Object> params, K pk) {
        handle.createUpdate(sql)
                .bindMap(params)
                .execute();
        return pk;
    }

    @Override
    public List<K> batchInsert(String sql, List<Map<String, Object>> paramsList) {
        return executeWriteBatch(sql, paramsList, getPKName(), pkType).generatedKeys();
    }

    @Override
    public <R> R inWriteBatch(Function<IDatabaseOperations<K>, R> callback) {
        if (handle.isInTransaction() || handle.getConfig(JdbiWrites.ExternalTransaction.class).isActive()) {
            return callback.apply(this);
        }
        return handle.inTransaction(ignored -> callback.apply(this));
    }

    @Override
    public <ID> PreparedBatchResult<ID> executeWriteBatch(String sql, List<Map<String, Object>> params,
                                                         String generatedKeyColumn, Class<ID> keyType) {
        try (PreparedBatch batch = handle.prepareBatch(sql)) {
            if (!params.isEmpty() && params.getFirst().isEmpty()) {
                // Jdbi needs a binding to register each parameterless DEFAULT VALUES row.
                batch.getConfig(SqlStatements.class).setUnusedBindingAllowed(true);
                params.forEach(ignored -> batch.bind("default_row", true).add());
            } else {
                params.forEach(batch::add);
            }
            if (generatedKeyColumn == null) {
                return new PreparedBatchResult<>(batch.execute(), List.of());
            }
            var execution = batch.executePreparedBatch(generatedKeyColumn);
            List<ID> keys = keyType == Object.class
                    ? execution.map((rs, context) -> keyType.cast(rs.getObject(1))).list()
                    : execution.mapTo(keyType).list();
            return new PreparedBatchResult<>(execution.modifiedRowCounts(), keys);
        }
    }

    @Override
    public Map<String, Object> row(String sql, List<Object> params) {
        Query query = handle.createQuery(sql);
        if (params != null && !params.isEmpty()) {
            for (int i = 0; i < params.size(); i++) {
                query.bind(i, params.get(i));
            }
        }
        return query.map(getRowMapper()).findOne().orElse(null);
    }

    @Override
    public Map<String, Object> row(String sql, Map<String, Object> params) {
        return handle.createQuery(sql)
                .bindMap(params)
                .map(getRowMapper())
                .findOne()
                .orElse(null);
    }

    @Override
    public List<Map<String, Object>> query(String sql, Map<String, Object> params) {
        return handle.createQuery(sql)
                .bindMap(params)
                .map(getRowMapper())
                .list();
    }

    @Override
    public List<Map<String, Object>> query(String sql, List<Object> params) {
        Query query = handle.createQuery(sql);
        if (params != null && !params.isEmpty()) {
            for (int i = 0; i < params.size(); i++) {
                query.bind(i, params.get(i));
            }
        }
        return query.map(getRowMapper()).list();
    }

    @Override
    public int update(String sql, Map<String, Object> params) {
        return handle.createUpdate(sql)
                .bindMap(params)
                .execute();
    }

    @Override
    public int update(String sql, List<Object> params) {
        Update update = handle.createUpdate(sql);
        if (params != null && !params.isEmpty()) {
            for (int i = 0; i < params.size(); i++) {
                update.bind(i, params.get(i));
            }
        }
        return update.execute();
    }

    @Override
    public int execute(String sql) {
        return handle.execute(sql);
    }

    @Override
    public int execute(String sql, Object... params) {
        return handle.execute(sql, params);
    }

    @Override
    public int execute(String sql, List<Object> params) {
        return handle.execute(sql, params.toArray());
    }

    @Override
    public Array createArray(List<Object> list, String type) {
        try {
            return handle.getConnection().createArrayOf(type, list.toArray());
        } catch (SQLException e) {
            throw new RuntimeException(e);
        }
    }
}
