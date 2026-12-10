# 版本变更

本文档按版本记录面向使用者的功能、行为、兼容性和迁移说明。

## 3.27.2

- 修复 3.27.1 新增 DAO 方法导致已有业务重载在创建 Repository 时失败的问题。Spring Boot 和 Quarkus 的业务接口可以同时使用 `default String queryFields(String field)`、显式 SQL 重载和内置字段投影。[分派与启动校验](API_CONTRACT.md#4-启动期校验fail-fast)

## 3.27.1

- Spring 多数据源场景中，独立批写按目标连接的事务状态执行。将连接池配置为手动提交时，由该数据源自己的事务管理器负责提交或回滚。[配置示例](BATCH_WRITES.md)
- PostgreSQL 普通继承父表无法保证可见记录的主键唯一，游标读取会报告映射错误。声明式分区表仍可续读。批量查键现在每个分块只引用一次目标表。[兼容边界与执行计划](SINGLE_TABLE_READS.md)
- Jdbi 将事务内读取的元数据与共享缓存隔离。并发加载列、索引及约束时，表对象在等待连接期间允许其他线程继续读取。

- Spring Boot 与 Quarkus 共用 Repository 分派，支持混合 Repository 的 `@SqlBatch`。实体与运行时表支持分块写入及逐行结果，已加入事务的写入由事务所有者决定是否重试。[批量写入契约](BATCH_WRITES.md)

- 静态实体和运行态表支持按游标续读、字段投影、分块查键与分组。单表聚合支持 HAVING、排序、Top N 和按组分页。使用 Java record pattern 解构 `AggregateQuery` 的代码需要适配新增组件。[读取契约及兼容说明](SINGLE_TABLE_READS.md)
- 迁移按目标表和依赖发现元数据，共享缓存失效后会丢弃在途旧结果。新增 PostgreSQL 和 MySQL 的 Flyway 历史数据回填、预检及恢复样例。[升级指南](SCHEMA_PLANNING_AND_FLYWAY.md)

## 3.27.0

### 新增

- `RuntimeTableGateway.queryFields(...)` 可按表元数据读取单表指定逻辑字段。结果保留请求顺序、字段类型转换和 SQL NULL，筛选、排序与分页可沿用原有 API。静态注解实体通过 `EntityMeta.asTableMeta()` 复用同一入口。

### 框架与兼容性

- Spring Boot starter 按 Spring Boot `4.2.0` 与 Spring Framework `7.1.0` 构建和验收。使用 starter 的宿主应统一到对应 Spring Boot BOM。原有 4.1 宿主使用普通 Gradle BOM 时可能解析出混用的 4.1 与 4.2 组件，升级前请检查应用的运行时依赖图。
- Quarkus 扩展和独立样例对齐到 `3.40.2`。Quarkus 插件、集成测试及 Checkstyle 解析到 Guava `33.7.2-jre`，Spring Boot 4.2 的日志桥接解析到 Log4j API `2.26.1`。
- 常规 Quarkus CI 强制执行 PostgreSQL 用例并留存 JUnit XML。独立 Spring Boot 消费者在临时 PostgreSQL 上验证 Jdbi SQL Object 与 ORM 写入均已回滚。

## 3.26.26

- 新增 `RuntimeTableGateway.exists(Criteria)`，复用现有字段映射和参数绑定，至多读取一条常量行来判断物理记录是否存在。
- 新增 `ConstraintViolationClassifier`，统一识别 PostgreSQL 和 MySQL 的唯一约束和非空约束错误。驱动提供结构化诊断时，结果可附带约束名或列名。
- Quarkus 扩展和独立消费者升级到 `3.40.1.2` LTS。直接使用的 Jackson 升到 `2.22.3`，Quarkus Gradle 插件构建类路径也使用该补丁版本。Quarkus 应用运行时依旧由 Quarkus BOM 管理。
- 根项目和 Spring Boot 消费者样例的 PostgreSQL JDBC 驱动升级到 `42.7.15`。Quarkus 应用中的驱动版本由 Quarkus BOM 管理。
- 修复 Quarkus PostgreSQL 集成测试占位地址覆盖 Testcontainers 连接地址的问题。PR 的变更检测使用事件记录的提交，主分支前移后仍可重跑。
- 启用 Dependabot 定期版本检查。

## 3.26.25

发布日期：2026-10-29

- 六个 Maven 模块统一为单次 bundle 发布，保留原坐标及附件；本地无签名消费者验证与正式签名发布分离，新增发布用量清单、上传前门禁及已有 deployment 的有界恢复。

## 3.26.24

发布日期：2026-10-29

- 修复 PostgreSQL 组合条件索引的重复迁移：保留布尔分组与优先级，识别元数据中的括号、布尔表达式、IN/ANY 与普通小写标识符引号差异。实际条件、数值类型转换、SQL 关键字与引号字段名、字面量大小写和大小写敏感列名的区别仍产生迁移计划。

## 3.26.23

发布日期：2026-10-18

- 修复事务内结构迁移使用共享元数据快照导致重复建表的问题。Jdbi 下每次 `SchemaManager.ensureTable` 独立发现结构，表、列、索引及约束的读取绑定同一 Handle；不会把该快照写入共享缓存。
- 新增 `IDatabaseOperations.withFreshDBInfo`、`IMetaDataLoader.withFreshDBInfo` 和 Jdbi 的显式 Handle 重载。第三方加载器默认保留旧行为，需要自行实现隔离发现。
- 元数据单项查询及默认 schema 解析不再依赖共享缓存预先初始化，保留 Spring／Quarkus 配置的默认 schema。
- 事务连接边界、接入示例与限制见 [`TRANSACTIONAL_SCHEMA_DISCOVERY.md`](TRANSACTIONAL_SCHEMA_DISCOVERY.md)。

## 3.26.22

发布日期：2026-10-04

### 新增

- 新增 `TableWrapper.dropIndexByName(String)` 和独立的 `IndexDrop` 删除选择器。

### 变更

- 移除 `dropIndex(Index)`，`getDroppedIndexes()` 改为返回 `List<IndexDrop>`；不再兼容猜测历史截断名称或普通／唯一自动名称的替换关系。
- 同名索引只通过最终定义完成替换；矛盾的删除与目标声明、重复目标名称在执行前拒绝。
- 已有表新增唯一索引归为 `DATA_VALIDATION_REQUIRED`，strict 拒绝；新表唯一索引保持安全增量。

### 修复

- 修复 PostgreSQL 忽略大小写匹配可能误删独立唯一索引，以及 MySQL 按列删除因大小写不一致静默失效的问题。
- 重叠删除选择器只生成一次 DROP，避免重复删除导致迁移中途失败。
- MySQL 的目标唯一约束与索引删除统一检查，避免跨 metadata 视图移除仍声明的唯一性；同名 `Index`／`UniqueConstraint` 重复声明在执行前拒绝。

### 迁移说明

- 破坏性变化和调用方修改方式见 [`UPGRADE_INDEX_MIGRATION.md`](UPGRADE_INDEX_MIGRATION.md)。本次不会自动重建数据库、删除或治理数据。

## 3.26.21

发布日期：2026-10-03

### 修复

- 修复 PostgreSQL 长索引名截断后重复建索引的问题；自动生成名称按 63 字节限制稳定缩短，识别已有截断名称，显式超长名称明确拒绝。
- 修复显式按列删除索引无法匹配唯一索引的问题；同列多索引时拒绝歧义，并支持命名索引精确删除。

### 迁移说明

- `ensureTable()` 返回是否发生结构变化，不代表是否新建表。新增更宽唯一索引不会隐式删除旧索引；需要删除时显式声明，并遵循 dry-run/strict/execute 策略。

## 3.26.20

发布日期：2026-09-22

### 新增

- 新增 programmatic schema 的原生 `UUID`、`TIMESTAMP_WITH_TIME_ZONE` 和 `DOUBLE` 类型。
- 新增复合主键、命名唯一约束、单列/复合外键及 `ON DELETE` 行为描述。
- 索引模型新增有序列、`ASC/DESC` 和 PostgreSQL predicate；非 PostgreSQL 数据库不再静默降级条件索引。
- Spring Boot starter 新增 `MuYunSchemaContributor + ManagedTable` 技术表注册入口，支持显式依赖、外键依赖推导和拓扑排序。
- 新增 `MuYunEntitySchemaCustomizer`，允许在 ORM 实体的唯一表模型上增量补充命名外键、有序索引和条件索引。
- `MigrationChange` 新增安全增量、需要数据校验、破坏性变更三级风险。

### 变更

- `SchemaManager` 直接执行已生成的迁移计划，dry-run、strict 判断、审计结果和实际 SQL 使用同一事实源。
- contributor 与 Repository 表进入统一物理表查重和依赖图；PostgreSQL APPLY 模式通过独立 JDBC 会话持有 session advisory lock。
- 元数据反查补齐主键、唯一约束、外键、索引顺序、方向和 PostgreSQL predicate。
- 索引使用确定性身份，排除 PostgreSQL constraint backing index；名称冲突和不支持的语义改为明确失败。
- DDL 执行失败后同样失效元数据缓存，保证重试基于数据库真实状态重新规划。

### 修复

- 修复 `@Column(unique = true)`、`@Indexed(name = "...")` 未进入 Schema 模型，以及字段单独使用 `@Id` 时解析空指针的问题。
- 修复 MySQL 新增未显式指定长度的 `VARCHAR` 列时生成非法 DDL；MySQL 使用兼容默认长度 255，PostgreSQL 保留无长度 `varchar` 语义。
- 修复默认 schema 物理身份、条件索引 literal 大小写、PostgreSQL 继承列、注释转义、MySQL 外键动作比较和异常路径锁释放等边界问题。

### 迁移说明

- PostgreSQL 迁移锁会话和迁移会话相互独立，连接池至少需要允许同时使用两个连接。
- 为保持兼容，实体字段的 `UUID`、`Instant`、`Double` 默认类型推断不变；需要原生物理类型时应显式声明 `ColumnType`。
- 本版本不提供任意 Java callback 数据迁移；数据回填仍需保持幂等，后续由版本化 SQL migration runner 承接。

## 3.26.19

发布日期：2026-09-19

### 新增

- `Criteria` / `CriteriaGroup` 新增 `likeIgnoreCase` 与 `orLikeIgnoreCase`，统一提供 PostgreSQL/MySQL 大小写无关模糊匹配。

### 变更

- 暂无。

### 修复

- 新增 MySQL 大小写敏感 collation 下的数据库回归验证。

### 迁移说明

- Unicode、重音符号和特定语言的大小写结果仍继承数据库 locale/collation 规则。

## 3.26.18

发布日期：2026-08-24

### 新增

- 暂无。

### 变更

- Maven publication、签名和 Sonatype 上传收敛到正式发布模块白名单。

### 修复

- Quarkus 集成测试模块和通用数据库测试模块不再生成或发布 Maven 元数据，避免 `enforcedPlatform(quarkus-bom)` 泄漏到消费者。

### 迁移说明

- 无需业务迁移。

## 3.26.17

发布日期：2026-08-24

### 新增

- 新增运行态单表聚合能力：`AggregateQuery` 支持 `COUNT/SUM/AVG/MIN/MAX` 与 `GROUP BY`，`AggregateResult/AggregateRow` 提供结构化结果。
- 聚合能力矩阵按 `TableMeta` 校验字段类型，并在 PostgreSQL/MySQL 实际数据库中验证数值、空集、日期、时间戳、布尔分组与自定义 codec 语义。

### 变更

- 聚合执行强制要求 `RuntimeTableGateway + TableMeta`；`aggregateResult` 成为正式入口，Map 返回的 `aggregate` 标记为废弃。
- `COUNT` 归一为 `Long`，`SUM/AVG` 归一为 `BigDecimal`。

### 修复

- 归一 PostgreSQL `int4`、`int8`、`bool` 等内部别名及数组别名，并补齐 `DEC` 到 `NUMERIC` 的 JDBC 别名归一。
- 统一 `TableBuilder` 与 `SchemaMigrationPlanner` 的列差异判定规则，同时保持 MySQL `DATETIME` 与 `TIMESTAMP` 的区别。

### 迁移说明

- 使用旧 resolver Gateway 执行聚合的调用方必须迁移为 `TableMeta` Gateway，并改用 `aggregateResult`；详见 `RUNTIME_METADATA_MIGRATION.md`。
- 若既有 MySQL 列为 `DATETIME`、模型声明为 `ColumnType.TIMESTAMP`，升级前应评估 ALTER 对时区转换和取值范围的影响。

## 3.26.15

发布日期：2026-07-08

### 新增

- 暂无。

### 变更

- 表结构迁移 dry-run 和直接建表路径统一使用带数据库方言上下文的列类型、默认值比较规则，减少 MySQL/PostgreSQL 元数据别名导致的重复迁移。
- `IMetaDataLoader` 契约明确要求在数据库支持注释时填充表和列描述，供迁移规划判断注释 DDL 幂等性。

### 修复

- 修复 MySQL 表注释、列注释通过 JDBC metadata 读不到时导致 comment DDL 反复生成的问题。
- 修复 PostgreSQL 字符串默认值读回为 `'value'::character varying` 时被误判为默认值变更的问题。
- 修复 `TableBuilder` 在连续执行列 DDL 后使用过期列元数据继续判断，可能引发重复或错误 DDL 的问题。

### 迁移说明

- 无需业务迁移。自定义 `IMetaDataLoader` 实现建议在 `getDBInfo()` 中补齐 `DBTable.description`，并在 `getColumnMap()` 中补齐 `DBColumn.description`。

## 3.26.14

发布日期：2026-06-29

### 新增

- 新增运行态表模型元数据 `TableMeta` / `FieldMeta` / `RuntimeFieldMeta`，让 runtime-defined records 可以显式提供字段名、列名、`ColumnType`、`elementColumnType`、字段 Java 类型和集合元素 Java 类型。
- `RuntimeTableGateway + TableMeta` 路径支持 `SET` / `JSON_SET` / PostgreSQL `ARRAY` 集合 Criteria：`contains`、`containsAny`、`containsAll`、`isEmpty`、`isNotEmpty`。
- `RuntimeTableGateway + TableMeta` 路径支持字段级 codec 和集合元素 `DatabaseValueConverter`，运行态集合字段的写入值、查询参数和读回值会按字段元数据转换。

### 变更

- `RuntimeTableGateway` 使用 `TableMeta` 或双向 `RuntimeColumnMapper` 构造时，`query/list/pageQuery` 默认返回逻辑字段 Map；需要物理列 Map 时使用 `queryColumns/listColumns/pageQueryColumns`。
- 静态实体和运行态表会在元数据解析阶段更早校验重复列、无效字段元数据和不支持的 `ARRAY` 元素类型，配置错误会提前以 `INVALID_MAPPING` 暴露。

### 修复

- 补齐 `RuntimeTableGateway + TableMeta` 在真实 MySQL/PostgreSQL 下的 `SET`、`JSON_SET`、PostgreSQL `ARRAY` 集合 Criteria 回归验证。

### 迁移说明

- 需要运行态集合 Criteria 或集合元素 codec 时，应从旧的单向 `CriteriaColumnResolver` 构造方式迁移到 `RuntimeTableGateway + TableMeta`。
- 旧的单向 `CriteriaColumnResolver` 构造方式保持兼容，只承诺简单字段到物理列解析；不承诺集合 Criteria 和字段级集合 codec。
- `query/list/pageQuery` 的返回键名可能因构造方式不同而不同：`TableMeta` / `RuntimeColumnMapper` 返回逻辑字段名，旧单向 resolver 返回底层物理列名。

## 3.26.13

发布日期：2026-06-29

### 新增

- 支持集合字段 Criteria 查询。静态实体 ORM 路径下，`SET` / `JSON_SET` / `ARRAY` 字段可使用 `contains`、`containsAny`、`containsAll`、`isEmpty`、`isNotEmpty`，并提供对应 `or*` 方法。
- 新增 `ColumnType.ARRAY`，用于 PostgreSQL 原生数组列。实体字段可声明为 `List<T>` / `Set<T>` / Java 数组，并通过 `@Column(type = ColumnType.ARRAY, elementType = ...)` 指定元素类型；当字段泛型可识别时，可自动推断元素类型。
- 集合字段读写统一走字段级 codec，`SET` / `JSON_SET` / `ARRAY` 的集合元素可复用自定义 `DatabaseValueConverter`，例如枚举 code 映射可以同时作用于字段值和查询参数。
- 新增 tag 触发的 Maven Central 发布 workflow。推送 `v<project.version>` tag 后，CI 会校验版本、运行测试并执行发布任务。

### 变更

- `String[]` / `int[]` 的默认类型映射由旧数组枚举收口到 `ColumnType.ARRAY`。
- `ColumnType.VARCHAR_ARRAY` 和 `ColumnType.INT_ARRAY` 标记为遗留入口；新代码建议统一使用 `ColumnType.ARRAY + elementType`。
- PostgreSQL 数组列建表、迁移比对、写入绑定和 Criteria 查询改为使用原生数组语义，不再把 CSV 字符串当作 ARRAY 输入。

### 修复

- 抽取 Criteria 方言表达式，补齐 PostgreSQL 数组 `contains` / `containsAny` / `containsAll` / 空集合判断的 SQL 编译与数据库回归验证。
- 改进 PostgreSQL array 类型比对，兼容数据库返回的 `_varchar`、`int4[]`、`timestamp without time zone[]` 等类型表示，减少重复迁移误判。

### 迁移说明

- `ColumnType.ARRAY` 第一阶段只支持 PostgreSQL。MySQL 不做 JSON 降级；在 MySQL 上建表、迁移或读写 ARRAY 字段会失败或由底层数据库拒绝。
- ARRAY 写入只接受 `Collection` 或 Java 数组，不再接受 CSV 字符串。历史上把 `"a,b,c"` 当数组写入的代码需要改成 `List.of("a", "b", "c")` 或数组。
- 集合 Criteria 查询只承诺支持静态实体 ORM 路径。`RuntimeTableGateway`、公开 `CriteriaColumnResolver`、`raw` 条件和 `SqlSubQuery` 没有字段元数据上下文，不会自动执行集合字段 codec。
- `containsAny(field, List.of())` 固定为 false 条件；`containsAll(field, List.of())` 固定为 true 条件。调用方如果把空集合视为“不加条件”，需要在业务代码中提前跳过该条件。

## 3.26.11

发布日期：2026-06-25

### 新增

- 新增 `DatabaseValueConverter` 扩展点，用于统一处理实体值、查询值与数据库值之间的转换。默认实现支持枚举、基础数值类型、布尔、`BigDecimal` / `BigInteger`、`Date`、`LocalDate`、`LocalDateTime`、`Instant` 等常见转换。
- Spring Boot starter 与 Quarkus extension 会自动发现并使用应用声明的 `DatabaseValueConverter` bean；没有自定义 bean 时使用默认转换器。
- 新增 `ColumnType.LONGTEXT`。MySQL 下映射为 `LONGTEXT`，PostgreSQL 下映射为 `TEXT`，适合大体积 JSON、导入导出快照和超长描述字段。
- `EntityDao`、`CrudRepository`、`SimpleEntityManager` 和 `RuntimeTableGateway` 新增不分页列表查询入口：`list(Criteria, Sort...)` / `list(Class<T>, Criteria, Sort...)` / `listColumns(...)`。
- `Criteria` 新增 `eqNullable` 和 `orEqNullable`，当值为 `null` 时自动编译为 `IS NULL` 条件。

### 变更

- `list(Criteria, PageRequest, Sort...)` 保留为分页兼容别名，语义等价于 `query(Criteria, PageRequest, Sort...)`；真正的不分页查询使用 `list(Criteria, Sort...)`。
- README 和契约文档收口到更完整的接入说明，明确普通 Java、Spring Boot、Quarkus、迁移存量 DAO/MyBatis-Plus 时的推荐入口。

### 修复

- EntityMapper 的值转换逻辑从分散实现收口到 `DatabaseValueConverter`，减少枚举、时间和数值类型在读写路径上的不一致。
- RuntimeTableGateway 补齐不分页列表查询能力，使运行时 Map 表访问与静态实体 DAO 的查询入口更一致。

### 迁移说明

- 自定义 `DatabaseValueConverter` 必须同时保证 `toDatabaseValue` 和 `fromDatabaseValue` 语义一致，尤其是枚举 code、集合元素和查询参数绑定场景。
- 自定义 `EntityDao` / `SimpleEntityManager` 实现如果没有覆盖新的 `list` 默认方法，调用不分页列表查询会抛出 `UnsupportedOperationException`；框架内置 Spring/Quarkus Repository 代理已支持该入口。
- 原有分页查询代码不需要改动；如果业务只是想“查全部匹配记录并排序”，优先改用新的不分页 `list(Criteria, Sort...)`。

## 3.26.9

发布日期：2026-06-15

### 新增

- 新增 Quarkus extension：`muyun-database-quarkus` runtime 模块和 `muyun-database-quarkus-deployment` deployment 模块。
- Quarkus 应用可通过 `net.ximatai.muyun.database.quarkus.MuYunRepository` 声明 Repository，并直接 CDI 注入使用。
- Quarkus Repository 支持 `EntityDao<T, ID>` 保留方法、Jdbi `@SqlQuery` / `@SqlUpdate` 注解方法，以及 Java interface default method。
- Quarkus 扩展提供默认 CDI bean，包括 `Jdbi`、`JdbiMetaDataLoader`、`IDatabaseOperations`、`EntityMetaResolver`、`SimpleEntityManager`、`MigrationOptions`、`MuYunSchemaManager` 和 `MuYunRepositoryFactory`。
- 新增 Quarkus 启动期表结构拉齐：全局配置 `muyun.database.repository-schema-mode=ENSURE/NONE`，仓库级 `@MuYunRepository(alignTable = ENABLED/DISABLED)` 可覆盖。
- 新增 `samples/quarkus-minimal`，演示 Quarkus 中最小接入、Repository CRUD、Jdbi SQL Object 方法和 `@Transactional` 回滚。
- 新增 Quarkus 发布 gate 脚本 `scripts/quarkus-release-gate.sh`，覆盖 JVM PostgreSQL 矩阵、H2 native smoke、外部 PostgreSQL native smoke 和白名单本地发布验证。

### 变更

- 项目文档从“Spring Boot starter 为主”扩展为普通 Java / Spring Boot / Quarkus 三条接入路径。
- Quarkus 配置前缀与 Spring Boot starter 保持一致，使用 `muyun.database.*`；枚举配置同时支持大写和短横线形式，例如 `DRY_RUN_STRICT` 或 `dry-run-strict`。
- Jdbi common plugin 默认安装；PostgreSQL 插件受 `install-postgres-plugins` 与 PostgreSQL driver class 双重条件保护。

### 修复

- 修正迁移规划中部分列定义比对和 schema migration 行为，补齐 Quarkus 表结构拉齐、事务、CRUD、SQL Object、PostgreSQL 矩阵和 native smoke 的自动化验收。
- 发布前 Quarkus 验证入口收口，避免误用根级 `publishAllPublicationsToMavenRepository` 发布 integration-test 等非发布模块。

### 迁移说明

- Quarkus 项目应依赖 `net.ximatai.muyun.database:muyun-database-quarkus`，不要依赖 Spring Boot starter；runtime 会声明对应 deployment artifact。
- Quarkus 使用独立注解 `net.ximatai.muyun.database.quarkus.MuYunRepository`，不要复用 Spring 包下的 `@MuYunRepository`。
- 启动期是否自动拉齐表结构由 `repository-schema-mode` 和仓库级 `alignTable` 共同决定。只读或注入型仓库建议显式使用 `alignTable = DISABLED`，避免启动时执行不需要的 DDL。
- Native image 已覆盖 H2 与外部 PostgreSQL smoke，但完整 dev mode reload 和完整 native 构建矩阵仍不作为当前承诺。
