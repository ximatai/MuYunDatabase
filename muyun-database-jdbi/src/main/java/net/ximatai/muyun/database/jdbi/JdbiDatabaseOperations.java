package net.ximatai.muyun.database.jdbi;

import net.ximatai.muyun.database.core.builder.TableWrapper;
import net.ximatai.muyun.database.core.metadata.DBInfo;
import net.ximatai.muyun.database.core.IDatabaseOperations;
import org.jdbi.v3.core.Handle;
import org.jdbi.v3.core.Jdbi;
import org.jdbi.v3.core.mapper.RowMapper;
import org.jdbi.v3.core.statement.Query;
import org.jdbi.v3.core.statement.Update;

import java.sql.Array;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.List;
import java.util.Map;
import java.util.function.BiFunction;
import java.util.function.Function;

/**
 * JDBI数据库操作实现类
 * 基于JDBI框架实现数据库的CRUD操作和数据类型转换
 */
public class JdbiDatabaseOperations<K> extends AbstractJdbiDatabaseOperations<K> {

    private final Jdbi jdbi;

    public JdbiDatabaseOperations(Jdbi jdbi, JdbiMetaDataLoader metaDataLoader, Class<K> pkType, String pkName) {
        super(metaDataLoader, pkType, pkName);
        this.jdbi = jdbi;
    }

    public Jdbi getJdbi() {
        return jdbi;
    }

    public Class<K> getPkType() {
        return pkType;
    }

    @Override
    public <R> R withFreshTableInfo(TableWrapper table, BiFunction<String, DBInfo, R> callback) {
        return getJdbi().withHandle(handle -> withFreshTableInfo(handle, table, callback));
    }

    /**
     * 设置自定义行映射器
     */
    public JdbiDatabaseOperations<K> setRowMapper(RowMapper<Map<String, Object>> rowMapper) {
        setRowMapperInternal(rowMapper);
        return this;
    }

    @Override
    public K insertWithPK(String sql, Map<String, Object> params, K pk) {
        withWriteRetry(handle ->
                handle.createUpdate(sql)
                        .attachToHandleForCleanup()
                        .bindMap(params)
                        .execute()
        );
        return pk;
    }

    @Override
    public K insert(String sql, Map<String, Object> params) {
        return insert(sql, params, getPKName());
    }

    @Override
    public K insert(String sql, Map<String, Object> params, String pkName) {
        return withWriteRetry(handle ->
                handle.createUpdate(sql)
                        .attachToHandleForCleanup()
                        .bindMap(params)
                        .executeAndReturnGeneratedKeys(pkName).mapTo(pkType).one());
    }

    @Override
    public List<K> batchInsert(String sql, List<Map<String, Object>> paramsList) {
        return inWriteBatch(tx -> tx.batchInsert(sql, paramsList));
    }

    @Override
    public <R> R inWriteBatch(Function<IDatabaseOperations<K>, R> callback) {
        return JdbiWrites.execute(jdbi, true, true, handle -> callback.apply(
                new HandleDatabaseOperations<>(handle, metaDataLoader, pkType, pkName)));
    }

    @Override
    public Map<String, Object> row(String sql, Map<String, Object> params) {
        return getJdbi().withHandle(handle -> (Map<String, Object>) handle.createQuery(sql)
                .attachToHandleForCleanup()
                .bindMap(params)
                .map(getRowMapper())
                .findOne()
                .orElse(null));
    }

    @Override
    public Map<String, Object> row(String sql, List<Object> params) {
        return getJdbi().withHandle(handle -> {
            Query query = handle.createQuery(sql).attachToHandleForCleanup();
            if (params != null && !params.isEmpty()) {
                for (int i = 0; i < params.size(); i++) {
                    query.bind(i, params.get(i));
                }
            }
            return query.map(getRowMapper()).findOne().orElse(null);
        });
    }

    @Override
    public List<Map<String, Object>> query(String sql, Map<String, Object> params) {
        return getJdbi().withHandle(handle ->
                handle.createQuery(sql)
                        .attachToHandleForCleanup()
                        .bindMap(params)
                        .map(getRowMapper())
                        .list());
    }

    @Override
    public List<Map<String, Object>> query(String sql, List<Object> params) {
        return getJdbi().withHandle(handle -> {
            Query query = handle.createQuery(sql).attachToHandleForCleanup();
            if (params != null && !params.isEmpty()) {
                for (int i = 0; i < params.size(); i++) {
                    query.bind(i, params.get(i));
                }
            }
            return query.map(getRowMapper()).list();
        });
    }

    @Override
    public int update(String sql, Map<String, Object> params) {
        return withWriteRetry(handle ->
                handle.createUpdate(sql)
                        .attachToHandleForCleanup()
                        .bindMap(params)
                        .execute());
    }

    @Override
    public int update(String sql, List<Object> params) {
        return withWriteRetry(handle -> {
            Update query = handle.createUpdate(sql).attachToHandleForCleanup();
            if (params != null && !params.isEmpty()) {
                for (int i = 0; i < params.size(); i++) {
                    query.bind(i, params.get(i));
                }
            }
            return query.execute();
        });
    }

    @Override
    public int execute(String sql) {
        return withWriteRetry(handle -> handle.execute(sql));
    }

    @Override
    public int execute(String sql, Object... params) {
        return withWriteRetry(handle -> handle.execute(sql, params));
    }

    @Override
    public int execute(String sql, List<Object> params) {
        return withWriteRetry(handle -> handle.execute(sql, params.toArray()));
    }

    @Override
    public Array createArray(List<Object> list, String type) {
        try {
            return getJdbi().withHandle(handle -> {
                Connection connection = handle.getConnection();
                return connection.createArrayOf(type, list.toArray());
            });
        } catch (SQLException e) {
            throw new RuntimeException(e);
        }
    }

    private <T> T withWriteRetry(Function<Handle, T> action) {
        return JdbiWrites.execute(jdbi, false, true, action);
    }
}
