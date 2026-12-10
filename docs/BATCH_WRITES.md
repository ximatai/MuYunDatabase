# 批量写入与事务重试

`EntityDao<T, ID>`、`CrudRepository<T, ID>` 和 `RuntimeTableGateway` 提供 `insertBatch`、`updateByIdBatch` 和 `upsertBatch`。直接使用 `SimpleEntityManager` 时，在同名方法的首参传入实体类。

```java
BatchWriteResult<String> inserted = repository.insertBatch(entities, 200);
List<String> ids = inserted.rows().stream().map(BatchWriteResult.Row::id).toList();

BatchWriteResult<Object> updated = gateway.updateByIdBatch(
        List.of(Map.of("id", "u-1", "displayName", "Lin")), 200);
OptionalLong affectedRows = updated.totalAffectedRows();
```

## 输入和结果

- `chunkSize` 必须大于零。空列表返回空结果。每块最多包含指定行数，相邻行的列集合或生成键需求变化时会提前分块。执行顺序和返回顺序保持与输入一致。对于列集合一致的输入，每块执行一次 JDBC prepared batch，使用 JDBC 驱动决定实际传输方式。
- 表必须有映射的单列主键。批内显式键经数据库参数转换后按 Java 相等性去重。数据库仍负责校验受排序规则、数值精度和约束影响的实际键相等性。
- 批插入使用显式键，或在键为空时读取 JDBC 生成键。缺失的列使用数据库默认值。实体插入沿用单条插入时省略空字段的规则，运行时 Map 中显式提供的非主键空值写入 SQL NULL。生成键通过返回值提供，实体和 Map 保持原值。生成键与输入数量对不上，或驱动无法映射生成键时，整个调用失败。数据库的序列或自增值在回滚后可能有间隙。
- 批更新要求已有主键，主键只用于定位行。每行至少提供一个可写字段。实体更新包含非主键的空字段，运行时 Map 只更新提供的字段。缺失记录的影响行数为 0。
- 批 upsert 使用方言原子语句，要求显式主键。PostgreSQL 使用该主键作为冲突目标。MySQL 使用 `ON DUPLICATE KEY UPDATE`，任意唯一约束冲突均可触发更新，返回的键是输入键。需要限定冲突目标时，调用方应确保其他唯一键不会与其他行冲突。
- 每行保留 JDBC 原始影响行数。MySQL 的 upsert 计数受驱动选项和插入、更新、无变化三种执行结果影响。JDBC 返回 `Statement.SUCCESS_NO_INFO` 时仍视为成功，`totalAffectedRows()` 返回空。结果表示语句执行情况，在外层事务中以该事务最终提交为准。
- 行校验与 JDBC 分块执行失败抛出 `BatchWriteException`，`fromIndex()` 和 `toIndex()` 定位原始输入的左闭右开范围，`getCause()` 保留底层错误。驱动无法可靠识别单行时，范围覆盖出错块。连接、表映射及提交等边界错误由各自的异常报告。

## SQL Object 分块

```java
@SqlBatch("insert into users (id, display_name) values (:id, :name)")
@BatchChunkSize(200)
int[] insertUsers(@Bind("id") List<String> ids, @Bind("name") List<String> names);
```

Spring 和 Quarkus 在启动时应用相同的 Repository 方法签名校验。两个框架的 `@MuYunRepository` 代理支持 Jdbi 的 `@SqlBatch` 和 `@BatchChunkSize`，保留 Jdbi 的参数和异常约定，返回值须在方法内读取完毕，例如 `int[]` 或生成键列表。没有外层事务且连接池采用默认 `autoCommit=true` 时，`transactional = true`（默认值）让代理为整个方法开启一个事务，覆盖所有块。`transactional = false` 时，调用方负责事务边界，独立调用的前块可以先提交。SQL Object 可接受一次性迭代器和自定义绑定，因此代理只执行一次。直接用 Jdbi `attach` 或 `onDemand` 取得的 SQL Object 保留 Jdbi 原有分块行为，可用 Jdbi 事务包住整个调用。

## 事务所有权

- 映射批写独立执行时，连接池应保持默认 `autoCommit=true`。MuYun 为整个调用开启一个本地事务，任一块失败即回滚整批。`JdbiDatabaseOperations` 独立写入及独立映射批写由 MuYun 处理可识别的序列化、死锁和锁等待失败，最多执行三次。独立 SQL Object 保留单次执行约定。
- 在 Spring、Quarkus 或原生 Jdbi 已开启的事务内，批量与单条写入加入同一个事务。写入失败应传播到事务边界，由事务所有者回滚并决定是否重跑整个事务。连接中断或其他提交结果不明确的失败直接传播。
- `JdbiTransactionRunner.inTransaction` 只执行回调一次。明确可重放的回调可用 `inRetryingTransaction`。该方法只在自己拥有事务时重跑整个回调，每次失败后先完成回滚。回调中的外部副作用以及单条实体插入对对象的变更需由调用方管理。

### Spring 手动提交连接池

如果连接池默认 `autoCommit=false`，请使用与 Repository 实际数据源 B 对应的 Spring 事务管理器，通过 `TransactionTemplate` 明确提交或回滚的边界。让批写异常传播到模板，以便事务管理器回滚整批。

```java
TransactionTemplate transactionForB = new TransactionTemplate(transactionManagerB);
int[] counts = transactionForB.execute(status -> repository.insertUsers(ids, names));
```

Jdbi 默认的本地事务处理器会把 `autoCommit=false` 视为已有事务，但仅凭此状态无法判断谁负责提交。Spring 的本地 JDBC 事务只提交其管理的数据源 A，即使 Spring 已把 B 的连接绑定到当前线程。B 缺少事务所有者时，批写可能正常返回而写入仍未持久化，连接归还池时可能回滚。
