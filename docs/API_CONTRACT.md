# API 稳定契约（冻结）

阅读提示：

- 适合对象：需要确认“能做/不能做”边界的研发与评审
- 建议前置：先跑通 [`QUICKSTART.md`](QUICKSTART.md) 再看本契约
- 若目标是迁移落地：继续阅读 [`REFACTOR_GUIDE.md`](REFACTOR_GUIDE.md)
- 若目标是运行态字段元数据迁移：继续阅读 [`RUNTIME_METADATA_MIGRATION.md`](RUNTIME_METADATA_MIGRATION.md)

## 1. 统一 DAO 契约

1. 统一入口为 `@MuYunRepository` + `EntityDao<T, ID>`。
2. 不支持方法名推断生成 SQL。
3. 支持以下三类方法：
   1. `EntityDao` 约定方法（开箱 CRUD/查询分页/表结构拉齐）。
   2. Java 接口默认方法。
   3. 显式 SQL 注解方法（Jdbi SQL Object 注解）。
4. 当仓库继承 `EntityDao<T, ID>` 时，框架自动为实体 `T` 注册 Jdbi BeanMapper，`@SqlQuery` 返回 `T` / `List<T>` 无需显式 `@RegisterBeanMapper`。
5. 上述自动映射仅作用于 `EntityDao` 混合仓库；纯 Jdbi DAO（未继承 `EntityDao`）遵循 Jdbi 默认映射规则。

## 2. EntityDao 方法集合（稳定）

```java
boolean ensureTable();
ID insert(T entity);
int updateById(T entity);
int updateByIdAndCondition(T entity, Map<String, Object> conditions);
int deleteById(ID id);
int deleteByIdAndCondition(ID id, Map<String, Object> conditions);
boolean existsById(ID id);
T findById(ID id);
List<T> query(Criteria criteria, PageRequest pageRequest, Sort... sorts);
List<T> list(Criteria criteria, Sort... sorts);
List<T> list(Criteria criteria, PageRequest pageRequest, Sort... sorts);
PageResult<T> pageQuery(Criteria criteria, PageRequest pageRequest, Sort... sorts);
PageResult<T> page(Criteria criteria, PageRequest pageRequest, Sort... sorts);
long count(Criteria criteria);
int upsert(T entity);
```

说明：`list(Criteria, Sort...)` 表示不分页列表查询；`list(Criteria, PageRequest, Sort...)` 是分页兼容别名，语义等价于 `query(Criteria, PageRequest, Sort...)`。

批量插入、按主键更新和 upsert 的分块、主键及影响行数约定见[批量写入与事务重试](BATCH_WRITES.md)。静态 Repository 的查询投影、游标、按键读取和聚合签名与实体管理器对应，实体类型由 Repository 的泛型确定。[单表读取指南](SINGLE_TABLE_READS.md)

## 3. 条件写契约（稳定）

1. `updateByIdAndCondition(T entity, Map<String, Object> conditions)` 以实体主键和附加条件共同定位记录。
2. `deleteByIdAndCondition(ID id, Map<String, Object> conditions)` 以主键和附加条件共同定位记录。
3. 静态 ORM 的主键列以实体元数据为准；`@Id(name = "...")` 声明的物理主键列会贯穿 `insert/find/update/delete/upsert` 和条件写执行路径，不回退到全局 `IDatabaseOperations.getPKName()`。
4. `conditions` 的 key 使用实体字段名，框架按实体映射解析为物理列名；实体元数据已映射的物理列名也可使用。
5. 条件字段不存在或字段名不安全时，直接抛出 ORM 映射/条件异常，不拼接 SQL。
6. 条件未命中时返回 `0`，不会抛出乐观锁或业务冲突异常；业务层可按影响行数解释冲突语义。
7. 条件写仍是单表能力，不承载租户、软删、生命周期、权限等业务语义。
8. 底层 Map 写入口 `patchUpdateItemWhere` / `deleteItemWhere` 必须提供至少一个表结构中存在的有效 where 字段；空 where 或仅包含未知字段时直接拒绝。
9. 局部更新必须提供至少一个可更新字段；主键字段不会进入 SET 子句，只有主键或未知字段时直接拒绝。
10. MuYunDatabase 默认不提供整表更新/整表删除捷径；确需批量操作时应使用显式 SQL 注解或调用方自有 SQL，并由业务侧承担权限、审计和风险控制。

## 4. 启动期校验（Fail Fast）

1. DAO 接口必须标注 `@MuYunRepository`。
2. 匹配 `EntityDao` 内置签名的方法由平台执行，禁止在其上声明 Jdbi SQL 注解。原有 CRUD 兼容签名也适用此规则。
3. 同名方法的参数列表不匹配任何内置或兼容签名时，接口默认方法执行其方法体；抽象方法须声明 `@SqlQuery`、`@SqlUpdate` 或 `@SqlBatch`。
4. 已匹配参数列表但返回类型不符合该签名要求，或抽象重载缺少 SQL 注解时，创建代理即失败。

## 5. 表结构拉齐策略（稳定）

1. 全局配置：`muyun.database.repository-schema-mode=NONE|ENSURE`。
2. 仓库级配置：`@MuYunRepository(alignTable = DEFAULT|ENABLED|DISABLED)`。
3. 优先级：仓库级显式配置优先于全局配置。
4. `DEFAULT` 表示跟随全局策略。
5. `MigrationResult.getStatements()` 保留 SQL 列表兼容输出。
6. `MigrationResult.getChanges()` 提供结构化迁移变化，包含变化类型、目标、SQL 和是否 non-additive，供 dry-run、治理和审计使用。
7. `MigrationResult.hasNonAdditiveChanges()` 必须与 `getChanges()` 明细一致；使用结构化构造器时聚合标记和逐条 `MigrationChange.isNonAdditive()` 不一致会直接拒绝。
8. 旧构造器生成的 `RAW_SQL` change 是兼容降级结果，只表达整体 SQL 和聚合 non-additive 标记；`SchemaManager` 规划出的 changes 才提供逐条分类。
9. `SchemaManager` 执行的 SQL 与返回的 `MigrationResult.getStatements()` 来自同一个迁移计划；不允许执行期再次独立推导结构变化。
10. `MigrationChange.getRisk()` 区分 `SAFE_ADDITIVE`、`DATA_VALIDATION_REQUIRED` 和 `DESTRUCTIVE`；后两者都属于 strict 模式拒绝的 non-additive change。

`ensureTable()` 的 boolean 返回值表示是否发生结构变更；已有表新增字段、索引或同步注释也返回 `true`，不能据此判断是否新建表。新增更宽的唯一索引不会隐式删除已有唯一索引。

索引的物理名称是身份，列顺序、排序方向、唯一性和 predicate 是定义。PostgreSQL 的名称和列名按带引号标识符精确比较，MySQL 忽略大小写。同名定义变化才自动替换；同列不同名索引独立存在，不通过历史截断名称或普通／唯一自动名称猜测归属。

所有 `addIndex` 重载只组装模型，允许先声明索引再声明列；列存在性与方言比较统一在规划阶段校验，未知列在执行任何 DDL 前拒绝。

显式删除索引时，`TableWrapper.dropIndex(List<String>)` 按无序列集合定位唯一匹配的普通或唯一索引；同列存在多个索引时明确拒绝歧义。需要精确选择时使用 `dropIndexByName(name)`，无需提供列、唯一性、排序或 predicate。删除模型为不可变 `IndexDrop`，不再复用 `Index` 定义；未匹配的删除请求是幂等 no-op，多个选择器命中同一索引只生成一次删除。

同一物理索引既要求删除又要求存在时，在执行任何 DDL 前拒绝，包括不存在或新建表场景。按列删除与目标索引的列集合重叠也拒绝；要替换不同名的同列旧索引，必须按旧物理名称删除。重复声明同一物理索引名同样拒绝，不按调用顺序决定优先级。

MySQL 的 `UNIQUE` 约束与其唯一索引共用物理对象，因此 `UniqueConstraint` 目标也进入同一套命名／按列／解析后身份冲突保护；不能同时用同名 `Index` 与 `UniqueConstraint` 重复声明它。未再声明的旧唯一约束可显式按其索引名删除，该操作会解除相应唯一性。PostgreSQL 的 constraint-owned backing index 不进入独立索引 metadata，不通过此删除入口移除约束。

目标索引的键列不得引用本次要求删除的列，包含 MySQL 的目标唯一约束。显式索引删除／替换先于列删除，避免列删除隐式清理索引后再次 DROP 失败；predicate 的任意 SQL 依赖不由平台解析。

删除或同名替换包含 `DESTRUCTIVE` change。已有表新增唯一索引标为 `DATA_VALIDATION_REQUIRED`，与唯一约束一致；新建空表的唯一索引仍为 `SAFE_ADDITIVE`。这些分类不代替数据校验或回填：dry-run 只返回计划，strict 拒绝前两类风险，execute 按计划执行并由数据库校验唯一性。升级及破坏性变更见 [`UPGRADE_INDEX_MIGRATION.md`](UPGRADE_INDEX_MIGRATION.md)。

### 5.1 通用技术表

1. 非实体技术表可由 Spring Bean 实现 `MuYunSchemaContributor` 注册，不要求声明 `EntityDao` Repository。
2. contributor 返回 `ManagedTable`，以稳定 ID 和 `dependsOn` 声明显式依赖；同一批表之间的外键依赖会自动推导。
3. 重复 ID、重复物理表声明、未知依赖和循环依赖会在执行 DDL 前失败。
4. contributor 与 Repository 表结构会合并为同一批 `ManagedTable`，统一进行物理表查重、依赖排序和迁移，并使用相同的 `MigrationOptions`。PostgreSQL APPLY 模式通过独立 JDBC 会话持有 session advisory lock，覆盖完整的规划和执行过程；启用默认的 `transaction-aware-data-source` 时，实际迁移动作还会由 Spring 事务包裹。显式关闭该配置只放弃事务包裹，不影响多实例互斥锁。由于锁会话和迁移会话相互独立，PostgreSQL 连接池必须至少允许同时使用两个连接。
5. programmatic schema 支持显式 `UUID`、`TIMESTAMP_WITH_TIME_ZONE`、`DOUBLE`、复合主键、命名唯一约束、单列/复合外键、索引排序方向和 PostgreSQL 条件索引。
6. PostgreSQL 专有条件索引在其他数据库上必须明确失败，不做语义降级。
7. 为保持兼容，本版本不会改变 `UUID`、`Instant`、`Double` 的实体字段默认类型推断；需要原生物理类型时必须显式声明 `ColumnType`。
8. ORM 实体需要补充注解暂未表达的外键、有序索引或条件索引时，使用 `MuYunEntitySchemaCustomizer.forEntity(...)` 增量修改实体解析出的 `TableWrapper`；不得再通过 contributor 重复声明同一物理表。
9. 同一实体的 customizer 按注入顺序累计应用，并在该实体元数据首次解析时只执行一次。Customizer 只负责补充表级约束、索引等 Schema 细节，不允许改名或重定义 ORM 映射字段，也不允许执行 DDL 或数据回填；定制后的表模型进入该实体的 Schema 迁移。
10. 非主键字段的 `@Column(unique = true)` 必须生成单列唯一索引；`@Indexed(name = "...")` 的显式名称必须进入最终索引模型。字段可单独使用 `@Id`，此时类型仍遵循兼容性的 Java 类型推断规则。

## 6. Criteria 组合契约（稳定）

1. `Criteria.copyOf(criteria)` 返回当前条件快照；源条件后续修改不会影响副本。
2. `criteria.and(other)` / `criteria.or(other)` 按组组合另一个 `Criteria` 的快照；`other` 后续修改不会影响组合结果。
3. 旧的 `andGroup(CriteriaGroup)` / `orGroup(CriteriaGroup)` 保持既有行为，适合调用方显式管理 group 生命周期。
4. `SET` / `JSON_SET` / `ARRAY` 字段支持集合查询：`contains(field, value)`、`containsAny(field, values)`、`containsAll(field, values)`、`isEmpty(field)`、`isNotEmpty(field)`，并提供对应 `or*` 方法。
5. 集合查询支持具备字段元数据的静态实体 ORM 路径和 `RuntimeTableGateway + TableMeta` 路径；只有单向 `CriteriaColumnResolver` 的公开编译路径不承诺支持集合查询。
6. `likeIgnoreCase` / `orLikeIgnoreCase` 表达大小写无关的 `LIKE` 语义；PostgreSQL 编译为 `ILIKE`，MySQL 编译为 `LOWER(column) LIKE LOWER(:value)`，字段解析和参数绑定规则与其他 Criteria 操作符一致。Unicode 字符、重音符号和特定语言的大小写结果继承数据库的 locale/collation 规则，不承诺 PostgreSQL/MySQL 之间完全相同的 Unicode case-fold 语义。
7. 集合查询用于非 `SET` / `JSON_SET` / `ARRAY` 字段时直接抛出 `INVALID_CRITERIA`。
8. `containsAny(field, List.of())` 固定编译为 false 条件；`containsAll(field, List.of())` 固定编译为 true 条件。
9. `contains` / `containsAny` / `containsAll` 的元素参数会经过集合元素 codec；例如声明了可识别泛型元素类型且配置了自定义 `DatabaseValueConverter` 时，枚举 code 会参与查询参数绑定。
10. `raw`、`SqlSubQuery` 及其参数没有字段上下文，不自动执行 `SET` / `JSON_SET` / `ARRAY` 字段 codec；需要调用方自行提供数据库侧表示。

## 7. 事务语义（稳定）

1. `@Transactional` 下，`EntityDao` 约定方法与 Jdbi SQL 注解方法必须共用同一事务边界。
2. 同一事务内任一步抛异常，全部回滚。
3. Jdbi 实现的 `SchemaManager.ensureTable` 每次使用独立的结构发现作用域，列、索引、主键、唯一约束和外键的延迟查询使用同一 Handle，不读写共享 `DBInfo` 快照。Spring 事务须使用事务感知数据源；显式 Jdbi 事务须使用 `TxContext.getOperations()`。
4. `withFreshDBInfo` 的元数据及延迟加载对象只在回调内有效。第三方 `IMetaDataLoader` 的默认实现保留旧行为，隔离发现需自行覆盖；此能力不提供并发 DDL 串行化。详见 [`TRANSACTIONAL_SCHEMA_DISCOVERY.md`](TRANSACTIONAL_SCHEMA_DISCOVERY.md)。

## 8. 边界声明

1. `EntityDao` 聚焦单表高频场景。
2. 复杂查询由 Jdbi SQL 注解方法或底层 SQL 承担。
3. 不提供关系映射 ORM（`1:N/N:N`、级联、延迟加载）。
4. `RuntimeTableGateway` 面向运行时定义的单表 Map 记录，输入 `TableMeta` 后提供 `insert/query/queryColumns/list/listColumns/pageQuery/pageQueryColumns/exists/count/aggregate/patchWhere/deleteWhere`。`exists(Criteria)` 使用 `SELECT 1 … LIMIT 1` 检查是否有匹配的物理记录。空条件检查表中是否有记录，租户和软删条件由调用方按需传入。
5. `TableMeta` 是运行态表模型元数据，包含 schema、tableName、字段名、列名、`ColumnType`、`elementColumnType`、字段 Java 类型、集合元素 Java 类型和可选 id 字段。
6. `RuntimeTableGateway + TableMeta` 路径会按字段元数据执行字段级 codec、集合元素 codec 和集合 Criteria 编译，支持 `SET` / `JSON_SET` / PostgreSQL `ARRAY`。
7. `RuntimeTableGateway` 只理解运行态单表字段元数据并复用 Criteria、分页、排序、count 和条件写 SQL 能力；不理解动态模块、生命周期、租户、软删、权限、审计或乐观锁语义。
8. 当 `RuntimeTableGateway` 使用 `TableMeta` 或双向 `RuntimeColumnMapper` 构造时，`query/list/pageQuery` 默认返回逻辑字段 Map；需要物理列 Map 时使用 `queryColumns/listColumns/pageQueryColumns`。
9. 旧的单向 `CriteriaColumnResolver` 构造方式保持兼容，只提供字段到物理列解析，不承诺集合 Criteria 和字段级集合 codec；`query/list/pageQuery` 返回底层物理列 Map。
10. `RuntimeTableGateway` 遇到未知字段或不安全列名时直接拒绝；`insert` 无有效字段时直接拒绝。
    `queryFields(fieldNames, criteria, pageRequest, sorts)` 仅支持 `TableMeta` 已声明的非空、无重复逻辑字段列表。
    查询只读取选定列，结果按请求顺序保留逻辑字段名、字段转换与 SQL NULL。筛选与排序可使用未选字段。
    调用方显式选择主键并提供租户、软删除条件及分页所需的稳定排序。
11. `Set<String>` 字段默认推断为 `ColumnType.SET`，使用 CSV 语义存入 `text` 列。
12. `ColumnType.SET` 写入时不允许元素包含英文逗号 `,`（否则拒绝写入），以避免 CSV 不可逆解析。
13. `ColumnType.SET` 支持集合 Criteria 查询，但属于 CSV 兼容路径；复杂、高频集合查询建议优先使用 `ColumnType.JSON_SET`。
14. `ColumnType.JSON_SET` 使用 JSON 字符串数组语义存入 `text` 列，适用于元素可能包含逗号的字符串集合，也是长期推荐的跨数据库集合查询主路径。
15. `ColumnType.JSON_SET` 必须通过 `@Column(type = ColumnType.JSON_SET)` 或 `TableMeta` 显式声明；默认 `Set<String>` 推断结果仍为 `ColumnType.SET`。
16. `ColumnType.JSON_SET` 的元素按字符串处理：写入时忽略 `null` 元素、按集合语义去重、保留首次出现顺序；空集合写入为 `[]`，字段值为 `null` 时写入为 `null`。
17. `ColumnType.JSON_SET` 读取非法 JSON 数组或写入非法 JSON 数组字符串时直接拒绝，不做静默降级。
18. `ColumnType.SET` / `ColumnType.JSON_SET` 字段声明了可识别泛型元素类型或 `TableMeta` 提供集合元素 Java 类型时，自定义 `DatabaseValueConverter` 可作用于集合元素；`JSON_SET` 底层仍保持 JSON 字符串数组语义。
19. `ColumnType.ARRAY` 表示 PostgreSQL 原生数组列，必须通过 `@Column(type = ColumnType.ARRAY, elementType = ...)` / `TableMeta` 显式声明元素类型，或在 `type = ARRAY` 且字段为 `List<T>` / Java数组时由系统推断元素类型。
20. `ColumnType.ARRAY` 第一阶段只支持 PostgreSQL；MySQL 不做 JSON 降级，建表/迁移、读写和 ARRAY 集合查询都会直接拒绝或由底层数据库拒绝。
21. `ColumnType.ARRAY` 写入只接受 `Collection` 或 Java 数组；空集合写入为空数组，字段值为 `null` 时写入为 `null`，不接受 CSV 字符串解析。
22. `ColumnType.ARRAY` 读取时按字段声明适配：`List<T>` 返回 `ArrayList<T>`，`Set<T>` 返回 `LinkedHashSet<T>`，`T[]` 返回 Java 数组；元素会经过字段级 `DatabaseValueConverter`。
23. `ColumnType.ARRAY` 的集合查询复用 `contains` / `containsAny` / `containsAll` / `isEmpty` / `isNotEmpty` API，PostgreSQL 下分别使用原生数组操作符和 `cardinality`。
24. `ColumnType.VARCHAR_ARRAY` / `ColumnType.INT_ARRAY` 属于遗留枚举，不作为新代码推荐入口；新数组列统一使用 `ColumnType.ARRAY + elementType`。
25. 静态实体管理器与使用 `TableMeta` 的 `RuntimeTableGateway` 共享单表聚合能力；旧单向 `CriteriaColumnResolver` 路径会直接拒绝聚合，以杜绝缺少类型元数据的治理豁口。`aggregateResult(Criteria, AggregateQuery)` 是正式入口，返回带投影定义的 `AggregateResult/AggregateRow`；Map 返回的 `aggregate` 已废弃，仅作迁移期兼容。
26. 聚合只提供单表、元数据校验后的 `COUNT/SUM/AVG/MIN/MAX` 与 `GROUP BY`；`SUM/AVG` 仅支持数值字段，`MIN/MAX` 仅支持可比较标量字段，`GROUP BY` 仅支持标量字段，且 `MIN/MAX` 与 `GROUP BY` 字段值会按字段 codec 转换。`COUNT` 固定返回 `Long`，`SUM/AVG` 固定返回 `BigDecimal`，空集或全 `NULL` 的 `SUM/AVG/MIN/MAX` 返回 `null`。`AggregateQuery.builder()` 提供 fluent 构造方式。字段必须是已知逻辑字段或物理列，不接受调用方 SQL 表达式。
27. `AggregateQuery` 是受限的投影 AST：支持按组键或聚合指标设置 HAVING、排序、Top N 与分页。分页 total 表示通过 HAVING 的组数，使用 Top N 时最多为 N。游标续读、按键分组与聚合示例见[单表读取指南](SINGLE_TABLE_READS.md)。
28. `aggregate` 不承载联表、租户、软删、权限、审计或业务维度；这些约束必须由上层先编译为传入的 `Criteria`，复杂 SQL 仍应使用显式 SQL Object。

下一步：若你在做历史项目改造，请按 [`REFACTOR_GUIDE.md`](REFACTOR_GUIDE.md) 的“推荐重构路径”执行；若你在做运行态字段元数据迁移，请按 [`RUNTIME_METADATA_MIGRATION.md`](RUNTIME_METADATA_MIGRATION.md) 执行。
