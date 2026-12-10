# 表结构规划与 Flyway 升级

## 表结构规划

`SchemaManager.ensureTable(table, options)` 每次在当前连接发现目标表的结构。Jdbi 只查询目标 schema、目标表及模型实际声明的继承父表。列、索引和约束按需读取。外键比较只读取目标表的引用定义，引用表的创建顺序仍由启动期的托管表排序或调用方负责。Spring 的事务感知连接、Quarkus 的连接接入和显式 Jdbi 事务沿用各自的事务边界。

真实 PostgreSQL 与 MySQL 用数据库目录定向读取表信息。Quarkus smoke 使用的 H2 PostgreSQL 兼容模式通过 JDBC 定向读取表和注释。MySQL 的 schema 和表名查找沿用服务器的大小写规则。

`getDBInfo()` 仍提供共享的全库快照，`withFreshDBInfo(callback)` 仍提供全库的独立发现。`withFreshTableInfo(table, callback)` 为结构规划提供按表发现，第三方 `IDatabaseOperations` 可继续通过 `withFreshDBInfo` 提供发现能力。回调收到解析后的 schema 与此次发现的元数据。请在回调内读取会延迟加载的表元数据。

共享快照完整加载后发布。`resetInfo()` 会切换快照代次，正在读取的旧代次无法在失效后重新发布，同时开始的冷读允许独立完成。显式 DDL 或外部迁移完成后，已运行进程可以在其事务提交后调用 `resetDBInfo()` 刷新共享元数据。结构规划始终独立发现，因此可直接重试规划并查看数据库当前状态。

```java
var preview = manager.ensureTable(model, MigrationOptions.dryRun());
for (var change : preview.getChanges()) {
    System.out.printf("%s %s %s%n", change.getRisk(), change.getTarget(), change.getSql());
}
```

方言组件比较数据库定义并生成 SQL，规划器按顺序生成每项 `MigrationChange` 并分类风险，执行器读取计划。在数据库状态相同且模型相同时，dry-run、strict 和执行使用相同的顺序和分类。执行会基于当时的数据库状态重新规划。

- `SAFE_ADDITIVE` 表示结构型增量，例如既有表新增可空列，或创建普通索引。索引创建仍可能消耗资源和持锁。
- `DATA_VALIDATION_REQUIRED` 表示已有数据须满足新定义，例如在既有表上新增唯一索引或新建无默认值的非空列。
- `DESTRUCTIVE` 包含删除列或索引、替换约束前删除旧约束以及修改既有列定义。条件索引变更按顺序删除旧索引并创建新索引。新索引仍按其是否唯一分类。
- `strict()` 和 `dryRunStrict()` 拒绝后两类风险。执行使用数据库提供的事务语义，失败会保留原始异常和失败步骤的附加异常，并使共享元数据失效。MySQL 的部分 DDL 会隐式提交，须检查数据库已执行的前序步骤。

PostgreSQL 条件索引比较识别常见反查形式，包括保留布尔分组的括号、布尔列与布尔常量的比较、文本 `IN` 与数据库生成的 `= ANY` 形式。条件的布尔优先级、字面量大小写与有语义的类型转换会影响比较。表达式等价以支持的归一化形式为限。

## Flyway 管理有历史数据的升级

由 Flyway 负责同一业务表的版本化 DDL、历史数据回填和最终约束。应用可对这些表使用 MuYun Repository、查询和 `SchemaManager` 的只读预检。Spring Boot 与 Quarkus 都可以为 Flyway 管理的仓库设置 `@MuYunRepository(alignTable = DISABLED)`。应用若全部采用 Flyway 管理，可设 `muyun.database.repository-schema-mode=NONE`，并检查仓库级显式覆盖。其余交由 MuYun 自动拉齐的表使用各自独立的模型和表名。

部署顺序为 Flyway 验证与升级、MuYun 结构预检、启动应用。可以在启动应用前运行独立升级任务。多个升级任务采用同一套脚本、schema、历史表及互斥入口。若旧服务实例仍会写入 NULL，收紧约束前需要停止旧写入或先部署能写入新字段的版本。示例按三个升级步骤支持分阶段上线。

可运行样例与恢复演练见 [Flyway 升级样例](../samples/flyway-upgrade/README.md)。
