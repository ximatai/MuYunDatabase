package net.ximatai.muyun.database.core;

import net.ximatai.muyun.database.core.exception.MuYunDatabaseException;
import net.ximatai.muyun.database.core.exception.TableNotFound;
import net.ximatai.muyun.database.core.builder.TableWrapper;
import net.ximatai.muyun.database.core.builder.sql.SchemaBuildRules;
import net.ximatai.muyun.database.core.metadata.DBInfo;
import net.ximatai.muyun.database.core.metadata.DBTable;
import net.ximatai.muyun.database.core.sql.SqlPlanBuilder;

import java.sql.Array;
import java.util.*;
import java.util.function.BiFunction;
import java.util.function.Function;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * 数据库操作接口
 * 定义数据库的CRUD操作和SQL构建方法
 */
public interface IDatabaseOperations<K> {

    /**
     * 获取元数据加载器
     */
    IMetaDataLoader getMetaDataLoader();

    /**
     * 获取数据库元数据信息
     */
    default DBInfo getDBInfo() {
        return getMetaDataLoader().getDBInfo();
    }

    /**
     * Discovers metadata for one callback on this operation's connection scope.
     * See {@link IMetaDataLoader#withFreshDBInfo(Function)} for loader guarantees
     * and the callback lifetime.
     */
    default <R> R withFreshDBInfo(Function<DBInfo, R> callback) {
        return getMetaDataLoader().withFreshDBInfo(callback);
    }

    /**
     * Discovers the target table and dependencies read by schema planning. The
     * callback receives the resolved schema and a snapshot scoped to this
     * invocation. Providers may fall back to full discovery.
     */
    default <R> R withFreshTableInfo(TableWrapper table, BiFunction<String, DBInfo, R> callback) {
        return withFreshDBInfo(info -> {
            String schema = table.getSchema();
            return callback.apply(schema == null || schema.isBlank() ? getDefaultSchemaName() : schema, info);
        });
    }

    /**
     * 重置数据库元数据信息
     */
    default void resetDBInfo() {
        getMetaDataLoader().resetInfo();
    }

    /**
     * 获取主键字段名
     */
    String getPKName();

    /**
     * 获取默认模式名称
     */
    default String getDefaultSchemaName() {
        return getDBInfo().getDefaultSchemaName();
    }

    /**
     * 转换数据为数据库格式
     * 根据表结构对数据进行类型转换
     */
    default Map<String, Object> transformDataForDB(DBTable dbTable, Map<String, Object> data) {
        return data;
    }

    /**
     * 兜底处理动态建表后的元数据缓存滞后：首次缺表时刷新缓存并重试一次。
     */
    default DBTable resolveTable(String schema, String tableName) {
        try {
            return getDBInfo().getSchema(schema).getTable(tableName);
        } catch (TableNotFound first) {
            resetDBInfo();
            return getDBInfo().getSchema(schema).getTable(tableName);
        }
    }

    /**
     * 构建插入SQL语句
     *
     * @param schema    模式名
     * @param tableName 表名
     * @param params    参数映射
     * @return 插入SQL语句
     */
    default String buildInsertSql(String schema, String tableName, Map<String, ?> params) {
        DBTable dbTable = resolveTable(schema, tableName);
        Objects.requireNonNull(dbTable);
        return SqlPlanBuilder.buildInsertSql(schema, tableName, params, dbTable.getColumnMap(), getDBInfo().getDatabaseType());
    }

    /**
     * 构建更新SQL语句
     *
     * @param schema    模式名
     * @param tableName 表名
     * @param params    参数映射
     * @param pkName    主键字段名
     * @return 更新SQL语句
     */
    default String buildUpdateSql(String schema, String tableName, Map<String, Object> params, String pkName) {
        DBTable dbTable = resolveTable(schema, tableName);
        Objects.requireNonNull(dbTable);
        return SqlPlanBuilder.buildUpdateSql(
                schema,
                tableName,
                params,
                dbTable.getColumnMap(),
                pkName,
                getDBInfo().getDatabaseType()
        );
    }

    /**
     * 插入单条记录（使用默认模式）
     */
    default K insertItem(String tableName, Map<String, Object> params) {
        return this.insertItem(getDefaultSchemaName(), tableName, params);
    }

    /**
     * 插入单条记录
     * 自动处理ID字段，支持自增ID和手动指定ID
     *
     * @return 插入记录的主键ID
     */
    default K insertItem(String schema, String tableName, Map<String, Object> params) {
        return insertItem(schema, tableName, params, getPKName());
    }

    /**
     * 插入单条记录，并显式指定主键列名。
     * 自动处理ID字段，支持自增ID和手动指定ID
     *
     * @return 插入记录的主键ID
     */
    default K insertItem(String schema, String tableName, Map<String, Object> params, String pkName) {
        DBTable table = resolveTable(schema, tableName);
        Map<String, Object> transformed = transformDataForDB(table, params);
        SqlPlanBuilder.InsertPlan plan = SqlPlanBuilder.prepareInsertPlan(
                schema,
                tableName,
                transformed,
                table.getColumnMap(),
                getDBInfo().getDatabaseType()
        );
        Map<String, Object> bindParams = SqlPlanBuilder.toBindMap(transformed, plan.columns(), plan.bindNames());

        // 使用Stream查找主键值
        Optional<K> pkValue = findPrimaryKeyValue(params, pkName);

        return pkValue.map(value -> this.insertWithPK(plan.sql(), bindParams, value))
                .orElseGet(() -> this.insert(plan.sql(), bindParams, pkName));
    }

    /**
     * 使用Stream优雅地查找主键值
     */
    @SuppressWarnings("unchecked")
    private Optional<K> findPrimaryKeyValue(Map<String, Object> params) {
        return findPrimaryKeyValue(params, getPKName());
    }

    @SuppressWarnings("unchecked")
    private Optional<K> findPrimaryKeyValue(Map<String, Object> params, String pkName) {
        return (Optional<K>) Stream.of(pkName, pkName.toUpperCase(), pkName.toLowerCase())
                .map(params::get)
                .filter(Objects::nonNull)
                .findFirst();
    }

    /**
     * Runs a complete mapped batch on a single transaction-bound operations instance.
     * Implementations must join an existing transaction or own a new transaction.
     */
    default <R> R inWriteBatch(java.util.function.Function<IDatabaseOperations<K>, R> callback) {
        throw new UnsupportedOperationException("Transactional writes are not supported by this IDatabaseOperations implementation");
    }

    default <ID> PreparedBatchResult<ID> executeWriteBatch(String sql, List<Map<String, Object>> params,
                                                          String generatedKeyColumn, Class<ID> keyType) {
        throw new UnsupportedOperationException("Prepared batch writes are not supported by this IDatabaseOperations implementation");
    }

    record PreparedBatchResult<ID>(int[] counts, List<ID> generatedKeys) {
    }

    /**
     * 批量插入记录（使用默认模式）
     */
    default List<K> insertList(String tableName, List<Map<String, Object>> list) {
        return this.insertList(getDefaultSchemaName(), tableName, list);
    }

    /**
     * 批量插入记录
     *
     * @return 插入记录的主键ID列表
     */
    default List<K> insertList(String schema, String tableName, List<Map<String, Object>> list) {
        Objects.requireNonNull(list, "The list must not be null");
        if (list.isEmpty()) {
            throw new IllegalArgumentException("The list must not be empty");
        }

        DBTable table = resolveTable(schema, tableName);
        List<Map<String, Object>> transformedList = list.stream().map(it -> transformDataForDB(table, it)).collect(Collectors.toList());
        SqlPlanBuilder.InsertPlan plan = SqlPlanBuilder.prepareInsertPlan(
                schema,
                tableName,
                transformedList.getFirst(),
                table.getColumnMap(),
                getDBInfo().getDatabaseType()
        );
        List<Map<String, Object>> bindParamsList = transformedList.stream()
                .map(row -> SqlPlanBuilder.toBindMap(row, plan.columns(), plan.bindNames()))
                .toList();
        return this.batchInsert(plan.sql(), bindParamsList);
    }

    /**
     * 更新记录（使用默认模式）
     */
    default int updateItem(String tableName, Map<String, Object> params) {
        return this.updateItem(getDefaultSchemaName(), tableName, params);
    }

    /**
     * 更新记录
     *
     * @return 影响的行数
     */
    default int updateItem(String schema, String tableName, Map<String, Object> params) {
        return updateItem(schema, tableName, params, getPKName());
    }

    /**
     * 更新记录，并显式指定主键列名。
     *
     * @return 影响的行数
     */
    default int updateItem(String schema, String tableName, Map<String, Object> params, String pkName) {
        DBTable table = resolveTable(schema, tableName);
        Map<String, Object> transformed = transformDataForDB(table, params);
        SqlPlanBuilder.PreparedSql plan = SqlPlanBuilder.prepareUpdateSql(
                schema,
                tableName,
                transformed,
                table.getColumnMap(),
                pkName,
                getDBInfo().getDatabaseType()
        );
        return this.update(plan.sql(), plan.params());
    }

    /**
     * 构建按主键局部字段更新 SQL。
     * 只更新 patchParams 中存在且属于表字段的列；主键字段永不进入 SET 子句。
     */
    default String buildPatchUpdateSql(String schema,
                                       String tableName,
                                       Map<String, Object> patchParams,
                                       String pkName,
                                       String pkBindName) {
        DBTable dbTable = resolveTable(schema, tableName);
        Objects.requireNonNull(dbTable);
        return SqlPlanBuilder.buildPatchUpdateSql(
                schema,
                tableName,
                patchParams,
                dbTable.getColumnMap(),
                pkName,
                pkBindName,
                getDBInfo().getDatabaseType()
        );
    }

    /**
     * 按主键执行局部字段更新（使用默认模式）。
     */
    default int patchUpdateItem(String tableName, K id, Map<String, Object> patchParams) {
        return patchUpdateItem(getDefaultSchemaName(), tableName, id, patchParams);
    }

    /**
     * 按主键执行局部字段更新。
     */
    default int patchUpdateItem(String schema, String tableName, K id, Map<String, Object> patchParams) {
        return patchUpdateItem(schema, tableName, id, patchParams, getPKName());
    }

    /**
     * 按主键执行局部字段更新，并显式指定主键列名。
     */
    default int patchUpdateItem(String schema, String tableName, K id, Map<String, Object> patchParams, String pkName) {
        if (id == null) {
            throw new MuYunDatabaseException("The primary key value must not be null");
        }
        Map<String, Object> safePatch = patchParams == null ? Collections.emptyMap() : patchParams;
        DBTable table = resolveTable(schema, tableName);
        Map<String, Object> transformedPatch = transformDataForDB(table, safePatch);

        String pkBindName = "__pk";
        SqlPlanBuilder.PreparedSql plan = SqlPlanBuilder.preparePatchUpdateSql(
                schema,
                tableName,
                transformedPatch,
                table.getColumnMap(),
                pkName,
                pkBindName,
                getDBInfo().getDatabaseType()
        );
        Map<String, Object> execParams = new HashMap<>(plan.params());
        execParams.put(pkBindName, id);
        return this.update(plan.sql(), execParams);
    }

    default int patchUpdateItemWhere(String tableName,
                                     Map<String, Object> patchParams,
                                     Map<String, Object> whereParams) {
        return patchUpdateItemWhere(getDefaultSchemaName(), tableName, patchParams, whereParams);
    }

    default int patchUpdateItemWhere(String schema,
                                     String tableName,
                                     Map<String, Object> patchParams,
                                     Map<String, Object> whereParams) {
        return patchUpdateItemWhere(schema, tableName, patchParams, whereParams, getPKName());
    }

    default int patchUpdateItemWhere(String schema,
                                     String tableName,
                                     Map<String, Object> patchParams,
                                     Map<String, Object> whereParams,
                                     String pkName) {
        Map<String, Object> safePatch = patchParams == null ? Collections.emptyMap() : patchParams;
        Map<String, Object> safeWhere = whereParams == null ? Collections.emptyMap() : whereParams;
        DBTable table = resolveTable(schema, tableName);
        Map<String, Object> transformedPatch = transformDataForDB(table, safePatch);
        transformedPatch.keySet().removeIf(key -> key.equalsIgnoreCase(pkName));
        Map<String, Object> transformedWhere = transformDataForDB(table, safeWhere);
        SqlPlanBuilder.PreparedSql plan = SqlPlanBuilder.preparePatchUpdateSql(
                schema,
                tableName,
                transformedPatch,
                transformedWhere,
                table.getColumnMap(),
                pkName,
                getDBInfo().getDatabaseType()
        );
        return this.update(plan.sql(), plan.params());
    }

    /**
     * 新增或修改记录
     *
     * @return 影响的行数
     */
    default int upsertItem(String schema, String tableName, Map<String, Object> params) {
        return upsertItem(schema, tableName, params, getPKName());
    }

    /**
     * 新增或修改记录，并显式指定主键列名。
     *
     * @return 影响的行数
     */
    default int upsertItem(String schema, String tableName, Map<String, Object> params, String pkName) {
        if (supportsAtomicUpsert()) {
            return atomicUpsertItem(schema, tableName, params, pkName);
        }

        return legacyUpsertItem(schema, tableName, params, pkName);
    }

    /**
     * 使用传统 SELECT + INSERT/UPDATE 路径执行 upsert。
     */
    default int legacyUpsertItem(String schema, String tableName, Map<String, Object> params) {
        return legacyUpsertItem(schema, tableName, params, getPKName());
    }

    /**
     * 使用传统 SELECT + INSERT/UPDATE 路径执行 upsert，并显式指定主键列名。
     */
    default int legacyUpsertItem(String schema, String tableName, Map<String, Object> params, String pkName) {

        Optional<K> pkValue = findPrimaryKeyValue(params, pkName);

        if (pkValue.isEmpty()) {
            throw new MuYunDatabaseException("The primary key value must not be null");
        }

        Map<String, Object> row = this.getItem(schema, tableName, pkValue.get(), pkName);

        if (row == null) {
            this.insertItem(schema, tableName, params, pkName);
            return 1;
        } else {
            return this.updateItem(schema, tableName, params, pkName);
        }

    }

    /**
     * 新增或修改记录
     *
     * @return 影响的行数
     */
    default int upsertItem(String tableName, Map<String, Object> params) {
        return this.upsertItem(getDefaultSchemaName(), tableName, params);
    }

    /**
     * 是否支持方言级原子 upsert
     */
    default boolean supportsAtomicUpsert() {
        return false;
    }

    /**
     * 使用数据库方言原子 upsert，默认不支持
     */
    default int atomicUpsertItem(String schema, String tableName, Map<String, Object> params) {
        throw new UnsupportedOperationException("Atomic upsert is not supported by this IDatabaseOperations implementation");
    }

    /**
     * 使用数据库方言原子 upsert，并显式指定主键列名。
     */
    default int atomicUpsertItem(String schema, String tableName, Map<String, Object> params, String pkName) {
        if (Objects.equals(pkName, getPKName())) {
            return atomicUpsertItem(schema, tableName, params);
        }
        throw new UnsupportedOperationException("Atomic upsert with explicit primary key is not supported by this IDatabaseOperations implementation");
    }

    default int atomicUpsertItem(String tableName, Map<String, Object> params) {
        return atomicUpsertItem(getDefaultSchemaName(), tableName, params);
    }

    default int legacyUpsertItem(String tableName, Map<String, Object> params) {
        return legacyUpsertItem(getDefaultSchemaName(), tableName, params);
    }

    /**
     * 删除记录（使用默认模式）
     */
    default int deleteItem(String tableName, K id) {
        return this.deleteItem(getDefaultSchemaName(), tableName, id);
    }

    /**
     * 删除记录
     *
     * @return 影响的行数
     */
    default int deleteItem(String schema, String tableName, K id) {
        return deleteItem(schema, tableName, id, getPKName());
    }

    /**
     * 删除记录，并显式指定主键列名。
     *
     * @return 影响的行数
     */
    default int deleteItem(String schema, String tableName, K id, String pkName) {
        DBTable dbTable = resolveTable(schema, tableName);
        Objects.requireNonNull(dbTable);

        return this.delete("DELETE FROM " + quoteSchemaTable(schema, tableName) + " WHERE " + quoteIdentifier(pkName) + "=:id", Collections.singletonMap("id", id));
    }

    default int deleteItemWhere(String tableName, Map<String, Object> whereParams) {
        return deleteItemWhere(getDefaultSchemaName(), tableName, whereParams);
    }

    default int deleteItemWhere(String schema, String tableName, Map<String, Object> whereParams) {
        DBTable table = resolveTable(schema, tableName);
        Map<String, Object> safeWhere = whereParams == null ? Collections.emptyMap() : whereParams;
        Map<String, Object> transformedWhere = transformDataForDB(table, safeWhere);
        SqlPlanBuilder.PreparedSql plan = SqlPlanBuilder.prepareDeleteSql(
                schema,
                tableName,
                transformedWhere,
                table.getColumnMap(),
                getDBInfo().getDatabaseType()
        );
        return this.delete(plan.sql(), plan.params());
    }

    /**
     * 查询单条记录（使用默认模式）
     */
    default Map<String, Object> getItem(String tableName, K id) {
        return this.getItem(getDefaultSchemaName(), tableName, id);
    }

    /**
     * 查询单条记录
     *
     * @return 记录映射，未找到时返回null
     */
    default Map<String, Object> getItem(String schema, String tableName, K id) {
        return getItem(schema, tableName, id, getPKName());
    }

    /**
     * 查询单条记录，并显式指定主键列名。
     *
     * @return 记录映射，未找到时返回null
     */
    default Map<String, Object> getItem(String schema, String tableName, K id, String pkName) {
        DBTable dbTable = resolveTable(schema, tableName);
        Objects.requireNonNull(dbTable);

        return this.row("SELECT * FROM " + quoteSchemaTable(schema, tableName) + " WHERE " + quoteIdentifier(pkName) + "=:id", Collections.singletonMap("id", id));
    }

    // 基础CRUD操作方法

    /**
     * 插入记录并返回主键
     */
    K insert(String sql, Map<String, Object> params);

    /**
     * 插入记录并返回指定主键列生成值。
     */
    default K insert(String sql, Map<String, Object> params, String pkName) {
        if (Objects.equals(pkName, getPKName())) {
            return insert(sql, params);
        }
        throw new UnsupportedOperationException("Insert with explicit primary key is not supported by this IDatabaseOperations implementation");
    }

    /**
     * 插入记录并返回主键
     */
    K insertWithPK(String sql, Map<String, Object> params, K pk);

    /**
     * 批量插入记录
     */
    List<K> batchInsert(String sql, List<Map<String, Object>> paramsList);

    /**
     * 查询单行（可变参数）
     */
    default Map<String, Object> row(String sql, Object... params) {
        return this.row(sql, Arrays.stream(params).collect(Collectors.toList()));
    }

    /**
     * 查询单行（列表参数）
     */
    Map<String, Object> row(String sql, List<Object> params);

    /**
     * 查询单行（映射参数）
     */
    Map<String, Object> row(String sql, Map<String, Object> params);

    /**
     * 查询单行（无参数）
     */
    default Map<String, Object> row(String sql) {
        return row(sql, Collections.emptyList());
    }

    /**
     * 查询多行（映射参数）
     */
    List<Map<String, Object>> query(String sql, Map<String, Object> params);

    /**
     * 查询多行（列表参数）
     */
    List<Map<String, Object>> query(String sql, List<Object> params);

    /**
     * 查询多行（可变参数）
     */
    default List<Map<String, Object>> query(String sql, Object... params) {
        return this.query(sql, Arrays.stream(params).collect(Collectors.toList()));
    }

    /**
     * 查询多行（无参数）
     */
    default List<Map<String, Object>> query(String sql) {
        return this.query(sql, Collections.emptyList());
    }

    /**
     * 更新操作（映射参数）
     */
    int update(String sql, Map<String, Object> params);

    /**
     * 更新操作（可变参数）
     */
    default int update(String sql, Object... params) {
        return this.update(sql, Arrays.stream(params).collect(Collectors.toList()));
    }

    /**
     * 更新操作（列表参数）
     */
    int update(String sql, List<Object> params);

    /**
     * 删除操作（映射参数）
     */
    default int delete(String sql, Map<String, Object> params) {
        return this.update(sql, params);
    }

    /**
     * 删除操作（可变参数）
     */
    default int delete(String sql, Object... params) {
        return this.update(sql, params);
    }

    /**
     * 删除操作（列表参数）
     */
    default int delete(String sql, List<?> params) {
        return this.update(sql, params);
    }

    /**
     * 执行SQL语句（无参数）
     */
    int execute(String sql);

    /**
     * 执行SQL语句（可变参数）
     */
    int execute(String sql, Object... params);

    /**
     * 执行SQL语句（列表参数）
     */
    int execute(String sql, List<Object> params);

    /**
     * 创建数据库数组对象
     */
    Array createArray(List<Object> list, String type);

    private String quoteIdentifier(String identifier) {
        return SchemaBuildRules.quoteIdentifier(identifier, getDBInfo().getDatabaseType());
    }

    private String quoteSchemaTable(String schema, String tableName) {
        return SchemaBuildRules.qualifiedName(schema, tableName, getDBInfo().getDatabaseType());
    }
}
