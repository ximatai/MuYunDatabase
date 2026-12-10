# 事务内结构发现与迁移

适用版本：3.26.23。

## 问题与修复

3.26.22 的 `JdbiMetaDataLoader.getDBInfo()` 使用实例共享缓存。事务 A 创建尚未提交的表后，连接 B 可以把不包含该表的快照写入缓存，导致 A 下次迁移重复建表。即使 A 在协调前 reset，B 也可能在 reset 与规划读取之间重新填充缓存。

Jdbi 实现现在为每次 `SchemaManager.ensureTable` 创建独立的元数据加载器，并将整个调用及表、列、索引、主键、唯一约束、外键的延迟读取绑定到本次 Handle。规划器只使用该快照。该快照不会读取或写入共享缓存，也不会被其他连接的 reset 或重新发现替换。执行成功或失败后仍保留原有共享缓存失效行为。dry-run、strict 校验、索引及约束治理继续使用原有规划逻辑。

## Spring 接入

现有 `MuYunSchemaManager`、`SchemaManager`、`TableBuilder` 和 ORM 的 ensureTable 入口自动使用新路径，调用方不必复制底层查询，也不必为迁移正确性额外调用 reset。

```java
@Transactional
public void publishModel(TableWrapper table) {
    schemaManager.ensureTable(table);
    // 本事务内即使再次协调，也能看到自身尚未提交的 DDL。
    schemaManager.ensureTable(table);
}
```

`schemaManager` 可为注入的 Spring `MuYunSchemaManager`。须使用同一 DataSource 及其事务管理器，并保持 `muyun.database.transaction-aware-data-source=true`（默认值）。关闭事务感知数据源、跨线程执行或使用另一个数据源不会自动加入原事务。

## 显式 Jdbi 事务

```java
transactionRunner.inTransactionVoid(tx -> {
    SchemaManager schema = new SchemaManager(tx.getOperations());
    schema.ensureTable(table);
    schema.ensureTable(table);
});
```

使用 `TxContext.getOperations()`，发现和执行均绑定 `TxContext` 的 Handle。事务提交、回滚和 Handle 的生命周期由调用方的事务入口管理，发现接口本身不提交、不回滚，也不关闭显式传入的 Handle。

## 独立发现 API

```java
boolean hasTable = operations.withFreshDBInfo(info -> {
    var schema = info.getSchema("public");
    return schema != null && schema.containsTable("business_model");
});

// 已持有 Handle 时，也可通过 Jdbi 加载器显式绑定。
List<String> columnNames = loader.withFreshDBInfo(handle, info ->
    List.copyOf(info.getSchema("public")
        .getTable("business_model").getColumnMap().keySet()));
```

`DBInfo`、`DBSchema`、`DBTable` 及其延迟元数据只在回调中使用，不得返回或保存到回调外；返回布尔值、字符串或自行复制的描述值即可。没有外层事务时，Jdbi 为本次调用保持一个 Handle，但不会自动创建事务。该 API 遵循数据库自身的隔离级别，不承诺多次查询构成比该级别更强的原子数据库快照。

第三方 `IMetaDataLoader` 的默认 `withFreshDBInfo` 保留旧行为。需要保证发现隔离和新鲜度的实现应覆盖该方法。

从 3.27.0 起，Jdbi 的 `getDBInfo()` 在普通连接上复用共享缓存，在受识别的 Jdbi、Spring 或 Quarkus 事务中从当前连接读取私有快照。同一 Jdbi Handle 可复用该快照，`resetDBInfo()` 会使快照失效。事务内读取共享表引用的延迟列或主键时，读取结果也与共享缓存隔离。同一框架事务中通过不同 Handle 发起的读取各自发现元数据。结构迁移继续通过独立发现 API 读取当前 Handle 上的结构。应用自行执行 DDL 时，仍应在需要重新发现结构时调用 `resetDBInfo()`。

本次修复不负责将独立事务中的并发 DDL 串行化。如果两个事务在各自真实视图中都未发现一张表，仍应使用项目现有迁移协调器或调用方的锁策略协调建表。

## 回归验证

`TransactionalSchemaDiscoveryIntegrationTest` 使用真实 PostgreSQL 17，覆盖：

- Spring 事务内重复协调；连接 B 在两次协调之间刷新共享缓存。
- A reset 后、规划发现前，等待 B 在线程内完成刷新后再继续 A；无需压力测试或 sleep 猜测交错。
- 主动回滚后物理表不存在，新事务可重新创建，提交后其他连接可发现。
- 延迟读取列、索引、主键、唯一约束和外键时仍能看到未提交 DDL，且共享快照不被写入事务结构。
- 显式 `JdbiTransactionRunner` Handle、未绑定的显式 Handle 及回调失败后的事务所有权、配置默认 schema、dry-run、strict 拒绝和迁移执行失败后的恢复。

```bash
./gradlew :muyun-database-spring-boot-starter:test \
  --tests '*TransactionalSchemaDiscoveryIntegrationTest'
./gradlew test -Pmuyun.postgres.it.required=true
```

需要 Docker。在 3.26.23 的原始回归验证中，临时恢复旧的共享缓存发现入口会使两个交错用例报 PostgreSQL `relation already exists`。

2026-10-18 本地验证：完整 `test -Pmuyun.postgres.it.required=true` 通过，446 项测试，0 失败、0 错误、0 跳过，包含上述 8 项回归、PostgreSQL／MySQL 和 Quarkus PostgreSQL JVM 测试。另已通过 GraalVM 25.0.2 下的 H2 与独立临时 PostgreSQL native smoke：H2 模式的通用用例通过、PostgreSQL 专用用例按设计跳过；PostgreSQL 模式的 2 项用例均实际执行并通过，包含事务回滚与 JSONB 插件 round-trip。`verifyReleaseTagVersion`（v3.26.23）及六个白名单模块 `publishReleaseToLocalRepository` 均通过。

## 接入版本

发布到 Maven Central 后，MuYunSpring 使用以下依赖，显式声明的其他 MuYunDatabase 模块也应统一到 3.26.23：

```kotlin
repositories {
    mavenCentral()
}

dependencies {
    implementation("net.ximatai.muyun.database:muyun-database-spring-boot-starter:3.26.23")
}
```

发布记录见 [v3.26.23](https://github.com/ximatai/MuYunDatabase/releases/tag/v3.26.23)。本版本不覆盖 3.26.22。发布前可从源码执行 `./gradlew publishToMavenLocal`，并在接入方启用 `mavenLocal()` 进行本机验证。
