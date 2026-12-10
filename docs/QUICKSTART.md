# 快速开始

阅读提示：

- 适合对象：首次接入、需要最小可运行示例的同学
- 建议前置：先浏览 [`../README.md`](../README.md) 了解模块边界
- 若关注稳定语义与约束：继续阅读 [`API_CONTRACT.md`](API_CONTRACT.md)
- 若需要迁移运行态字段配置：继续阅读 [`RUNTIME_METADATA_MIGRATION.md`](RUNTIME_METADATA_MIGRATION.md)

## 0. 前置条件

1. Java 21+（若使用 `1.26.+` 版本可兼容 Java 8）。
2. 可用的 MySQL 或 PostgreSQL 数据库。
3. 已准备 `DataSource`（纯 Jdbi 场景）或 Spring Boot `spring.datasource.*` 配置（Spring 场景）。

## 1. 场景 A：不耦合 Spring（纯 Jdbi）

目标：快速体验 `db`（底层 Map 风格）与 `orm`（上层实体风格）两套调用方式。

### 1.1 依赖

```groovy
dependencies {
    implementation("net.ximatai.muyun.database:muyun-database-jdbi:3.27.2")
}
```

```xml
<dependency>
  <groupId>net.ximatai.muyun.database</groupId>
  <artifactId>muyun-database-jdbi</artifactId>
  <version>3.27.2</version>
</dependency>
```

### 1.2 命令式建表（`TableBuilder.build(TableWrapper)`）

```java
// 首次建表
TableWrapper userTable = TableWrapper.withName("demo_user")
        .setPrimaryKey(PredefinedColumn.Id.POSTGRES.toColumn()) // MySQL 可改为 PredefinedColumn.Id.MYSQL.toColumn()
        .addColumn(Column.of("v_name").setLength(64))
        .addColumn(Column.of("i_age"));

boolean created = new TableBuilder(db).build(userTable);

// 存量表增字段：再次 build 同名表结构即可增量变更
TableWrapper userTableV2 = TableWrapper.withName("demo_user")
        .addColumn(Column.of("v_email").setLength(128));

boolean changed = new TableBuilder(db).build(userTableV2);
```

> 说明：`build(...)` 会按当前元数据做增量对齐。新表返回 `true`，已有表发生结构变化时也会执行变更。

### 1.3 定义实体（自动建表 + ORM）

```java
@Table(name = "demo_user")
class UserEntity {
    @Id
    @Column(length = 64)
    public String id;

    @Column(name = "v_name", length = 64)
    public String name;

    @Column(name = "i_age")
    public Integer age;
}
```

### 1.4 初始化并执行最小闭环

```java
// Step 1) 初始化核心对象
Jdbi jdbi = Jdbi.create(dataSource).setSqlLogger(new Slf4JSqlLogger());
JdbiMetaDataLoader loader = new JdbiMetaDataLoader(jdbi);
JdbiDatabaseOperations<String> db = new JdbiDatabaseOperations<>(jdbi, loader, String.class, "id");
SimpleEntityManager orm = new DefaultSimpleEntityManager(db);

// Step 2) 自动建表（基于注解）
orm.ensureTable(UserEntity.class);

// Step 3A) 底层能力：Map 风格 CRUD
String rawId = db.insertItem("demo_user", Map.of(
        "id", "u_10",
        "v_name", "dave",
        "i_age", 25
));
Map<String, Object> rawRow = db.getItem("demo_user", rawId);
db.patchUpdateItem("demo_user", rawId, Map.of("v_name", "dave-v2"));

// Step 3B) 上层能力：实体风格 CRUD
UserEntity user = new UserEntity();
user.id = "u_1";
user.name = "alice";
user.age = 18;
orm.insert(user);
UserEntity loaded = orm.findById(UserEntity.class, user.id);

// Step 3C) Criteria 查询 + 排序 + 分页
List<UserEntity> rows = orm.query(
        UserEntity.class,
        Criteria.of().eq("v_name", "alice").gte("i_age", 18),
        PageRequest.of(1, 20),
        Sort.desc("i_age")
);

```

### 1.4.1 `Set<String>` 字段映射（CSV 存储）

```java
@Table(name = "demo_role")
class RoleEntity {
    @Id
    @Column(length = 64)
    public String id;

    // type 可省略：会自动推断为 ColumnType.SET
    @Column
    public Set<String> memberIds;
}
```

说明：

1. `Set<String>` 默认映射为 `ColumnType.SET`，底层按 CSV 写入 `text` 列。
2. 读回时会做去重与空白裁剪（如 `" u1 ,u2,,u1"` -> `["u1", "u2"]`）。
3. 为保证 CSV 可逆，写入时集合元素不允许包含英文逗号 `,`，否则抛出 `IllegalArgumentException`。

如果集合元素可能包含逗号，显式使用 `ColumnType.JSON_SET`：

```java
@Table(name = "demo_article")
class ArticleEntity {
    @Id
    @Column(length = 64)
    public String id;

    @Column(type = ColumnType.JSON_SET)
    public Set<String> tags;
}
```

说明：

1. `ColumnType.JSON_SET` 底层仍写入 `text` 列，但内容是 JSON 字符串数组，如 `["tech, ai","database"]`。
2. 写入时忽略 `null` 元素、按集合语义去重、保留首次出现顺序；空集合写入为 `[]`，字段值为 `null` 时写入为 `null`。
3. 读取或写入非法 JSON 数组字符串会直接失败，不会静默降级为单个元素。
4. 核心模块内置轻量 JSON 数组解析器；如需使用 Jackson 解析器，可额外引入 `muyun-database-core-json-jackson`。
5. 若集合字段声明了可识别泛型元素类型，自定义 `DatabaseValueConverter` 可作用于 SET/JSON_SET 的集合元素。

### 1.4.2 运行态单表记录（`RuntimeTableGateway + TableMeta`）

当表结构和字段模型来自运行时配置，而不是 Java 静态实体时，使用 `TableMeta` 声明字段元数据。这样运行态 Map 记录也能使用集合 Criteria、字段级 codec 和逻辑字段名返回。

```java
enum Status {
    ENABLED("E"),
    DISABLED("D");

    private final String code;

    Status(String code) {
        this.code = code;
    }

    String code() {
        return code;
    }

    static Status fromCode(String code) {
        return "D".equals(code) ? DISABLED : ENABLED;
    }
}

DatabaseValueConverter statusConverter = new DatabaseValueConverter() {
    @Override
    public Object toDatabaseValue(Object value) {
        if (value instanceof Status status) {
            return status.code();
        }
        return DatabaseValueConverter.DEFAULT.toDatabaseValue(value);
    }

    @Override
    public Object fromDatabaseValue(Object value, Class<?> targetType) {
        if (targetType == Status.class && value != null) {
            return Status.fromCode(String.valueOf(value));
        }
        return DatabaseValueConverter.DEFAULT.fromDatabaseValue(value, targetType);
    }
};

String tableName = "demo_runtime_user";
new TableBuilder(db).build(TableWrapper.withName(tableName)
        .setPrimaryKey(Column.of("id").setType(ColumnType.VARCHAR).setLength(64))
        .addColumn(Column.of("v_name").setLength(64))
        .addColumn(Column.of("csv_tags").setType(ColumnType.SET))
        .addColumn(Column.of("json_statuses").setType(ColumnType.JSON_SET)));

TableMeta tableMeta = TableMeta.builder(db.getDefaultSchemaName(), tableName)
        .id("id", "id", ColumnType.VARCHAR, String.class)
        .field("name", "v_name", ColumnType.VARCHAR, String.class)
        .csvSet("tags", "csv_tags", Set.class, String.class)
        .jsonSet("statuses", "json_statuses", Set.class, Status.class)
        .build();

RuntimeTableGateway users = RuntimeTableGateway.of(db, tableMeta, statusConverter);

users.insert(Map.of(
        "id", "u_1",
        "name", "runtime-alice",
        "tags", Set.of("admin", "report"),
        "statuses", Set.of(Status.ENABLED)
));

List<Map<String, Object>> logicalRows = users.query(
        Criteria.of().containsAny("statuses", List.of(Status.ENABLED)),
        PageRequest.of(1, 20),
        Sort.asc("name")
);

// query/list/pageQuery(...).getRecords() 返回逻辑字段名：name、tags、statuses
Set<Status> statuses = (Set<Status>) logicalRows.getFirst().get("statuses");

// queryColumns/listColumns/pageQueryColumns 返回物理列名：v_name、csv_tags、json_statuses
List<Map<String, Object>> columnRows = users.listColumns(
        Criteria.of().contains("tags", "admin")
);
Object rawJsonStatuses = columnRows.getFirst().get("json_statuses");
```

说明：

1. `RuntimeTableGateway` 旧的 `CriteriaColumnResolver` 构造方式仍可用于简单字段到列名解析，但不承诺集合字段 codec。
2. 需要 `contains` / `containsAny` / `containsAll` / `isEmpty` / `isNotEmpty` 时，应优先使用 `TableMeta` 构造入口。
3. PostgreSQL 原生数组字段使用 `TableMeta.builder(...).array("labels", "labels", ColumnType.VARCHAR, List.class, String.class)` 声明。

### 1.5 迁移控制（可选）

```java
// 只预览 SQL，不执行
MigrationResult dryRun = orm.ensureTable(UserEntity.class, MigrationOptions.dryRun());

// 严格模式：遇到非增量变更直接拒绝
orm.ensureTable(UserEntity.class, MigrationOptions.dryRunStrict());
```

## 2. 场景 B：耦合 Spring Boot（`@Transactional`）

目标：以 `@MuYunRepository + EntityDao` 作为默认主路径，在 Spring 管理事务下统一处理 `CRUD + 特例 SQL（显式 SQL 注解）+ 表结构拉齐`。

### 2.1 依赖

使用 `3.27.2` starter 时，请将应用的依赖管理对齐到 Spring Boot `4.2.0` BOM，由该 BOM 统一管理 Spring Framework `7.1.0`。

```groovy
dependencies {
    implementation("net.ximatai.muyun.database:muyun-database-spring-boot-starter:3.27.2")
}
```

### 2.2 配置

```yaml
spring:
  datasource:
    url: jdbc:postgresql://localhost:5432/testdb
    username: testuser
    password: testpass

muyun:
  database:
    primary-key-name: id
    primary-key-type: STRING
    default-schema: public
    migration-mode: APPLY # APPLY | DRY_RUN | DRY_RUN_STRICT
    repository-schema-mode: ENSURE # NONE | ENSURE
    transaction-aware-data-source: true
```

### 2.3 推荐主路径：`@MuYunRepository` + `EntityDao`（开箱 CRUD + 特例 SQL）

```java
@Configuration
@EnableMuYunRepositories(basePackageClasses = UserRepository.class)
class DaoConfig {
}

@MuYunRepository(alignTable = MuYunRepository.AlignTable.DEFAULT)
interface UserRepository extends EntityDao<UserEntity, String> {
    @org.jdbi.v3.sqlobject.statement.SqlQuery("select id, v_name as name, i_age as age from public.demo_user where id = :id")
    UserEntity findByIdViaSql(@org.jdbi.v3.sqlobject.customizer.Bind("id") String id);

    @org.jdbi.v3.sqlobject.statement.SqlUpdate("update public.demo_user set v_name = :name where id = :id")
    int rename(@org.jdbi.v3.sqlobject.customizer.Bind("id") String id,
               @org.jdbi.v3.sqlobject.customizer.Bind("name") String name);
}

@Service
class UserService {
    private final UserRepository userRepository;

    UserService(UserRepository userRepository) {
        this.userRepository = userRepository;
    }

    @Transactional
    public void demo() {
        UserEntity user = new UserEntity();
        user.id = "u_20";
        user.name = "neo";
        user.age = 22;

        userRepository.insert(user);              // 开箱 CRUD（EntityDao）
        userRepository.rename("u_20", "neo_v2"); // 特例 SQL
    }
}
```

说明：当仓库继承 `EntityDao<T, ID>` 时，框架会自动为 `T` 注册 Jdbi BeanMapper，因此 `@SqlQuery` 返回 `T` / `List<T>` 默认无需显式 `@RegisterBeanMapper`。若列名与属性名不一致，请在 SQL 中使用别名对齐（例如 `v_name as name`）。

### 2.4 事务演示（同一 DAO 内混合 CRUD + 特例 SQL）

```java
@Service
class UserService {
    private final UserRepository userRepository;

    UserService(UserRepository userRepository) {
        this.userRepository = userRepository;
    }

    @Transactional
    public void createWithRollbackDemo() {
        UserEntity user = new UserEntity();
        user.id = "u_3";
        user.name = "carol";
        user.age = 21;
        userRepository.insert(user);         // CRUD
        userRepository.rename("u_3", "c2"); // 特例 SQL

        // throw new RuntimeException("force rollback");
    }
}
```

### 2.5 表结构拉齐：全局与仓库级覆盖

```java
// 全局：跟随配置 muyun.database.repository-schema-mode
@MuYunRepository(alignTable = MuYunRepository.AlignTable.DEFAULT)
interface UserRepository extends EntityDao<UserEntity, String> {
}

// 局部：强制当前仓库参与拉齐（即使全局是 NONE）
@MuYunRepository(alignTable = MuYunRepository.AlignTable.ENABLED)
interface OrderRepository extends EntityDao<OrderEntity, String> {
}

// 局部：跳过当前仓库拉齐（即使全局是 ENSURE）
@MuYunRepository(alignTable = MuYunRepository.AlignTable.DISABLED)
interface AuditLogRepository extends EntityDao<AuditLogEntity, String> {
}
```

### 2.6 可选低层能力（仅在必要时使用）

`IDatabaseOperations` 与底层 SQL 仍可用，但建议仅用于特殊场景（例如历史 SQL 复用、极端性能调优或跨表手工 SQL），常规业务默认优先 `@MuYunRepository + EntityDao`。

### 2.7 注册非实体技术表

租约、outbox、幂等记录等技术表无需创建伪实体 Repository，可以直接贡献结构模型：

```java
@Bean
MuYunSchemaContributor gatewaySchema() {
    TableWrapper sessions = TableWrapper.withName("gateway_sessions")
            .addColumn(Column.of("tenant_id").setType(ColumnType.VARCHAR).setLength(128))
            .addColumn(Column.of("session_id").setType(ColumnType.UUID))
            .addColumn(Column.of("created_at").setType(ColumnType.TIMESTAMP_WITH_TIME_ZONE))
            .setPrimaryKey(PrimaryKeyConstraint.named(
                    "pk_gateway_sessions", "tenant_id", "session_id"));

    TableWrapper participants = TableWrapper.withName("gateway_participants")
            .addColumn(Column.of("tenant_id").setType(ColumnType.VARCHAR).setLength(128))
            .addColumn(Column.of("session_id").setType(ColumnType.UUID))
            .addColumn(Column.of("participant_id").setType(ColumnType.VARCHAR).setLength(128))
            .setPrimaryKey(PrimaryKeyConstraint.named(
                    "pk_gateway_participants", "tenant_id", "session_id", "participant_id"))
            .addForeignKey(ForeignKeyConstraint.named(
                    "fk_gateway_participants_session",
                    List.of("tenant_id", "session_id"),
                    "gateway_sessions",
                    List.of("tenant_id", "session_id"),
                    ForeignKeyAction.CASCADE));

    return () -> List.of(
            ManagedTable.of("sessions", sessions),
            new ManagedTable("participants", participants, Set.of("sessions"))
    );
}
```

Starter 会在应用可服务前将 contributor 与需要拉齐的 Repository 实体合并，统一完成物理表查重、拓扑排序和结构拉齐，并尊重全局 `migration-mode`。PostgreSQL APPLY 模式会使用独立 JDBC 会话持有 session advisory lock，避免多个实例同时迁移；启用默认的 `transaction-aware-data-source` 时，实际迁移动作还会由 Spring 事务包裹，关闭该配置只放弃事务包裹。锁会话与迁移会话相互独立，因此 PostgreSQL 连接池至少需要允许同时使用两个连接。条件索引仅在 PostgreSQL 上受支持，其他数据库会在规划阶段明确失败。

### 2.8 为 ORM 实体补充高级 Schema

实体仍然是表结构的唯一基础定义；需要命名外键、有序索引或 PostgreSQL 条件索引时，使用 `MuYunEntitySchemaCustomizer` 增量补充，不要通过 contributor 重复声明同一张物理表，也不需要关闭 Repository 拉齐：

```java
@Bean
MuYunEntitySchemaCustomizer<OrderEntity> orderEntitySchema() {
    return MuYunEntitySchemaCustomizer.forEntity(
            OrderEntity.class,
            table -> table
                    .addForeignKey(ForeignKeyConstraint.named(
                            "fk_order_tenant",
                            List.of("tenant_id"),
                            "tenant",
                            List.of("id"),
                            ForeignKeyAction.CASCADE))
                    .addIndex(Index.of(List.of(
                                    IndexColumn.asc("tenant_id"),
                                    IndexColumn.desc("created_at")), false)
                            .named("idx_order_tenant_created"))
                    .addIndex(new Index("created_at", false)
                            .named("idx_order_pending_created")
                            .predicate("status = 'PENDING'"))
    );
}
```

Customizer 按 Spring `@Order` 顺序执行，并且只在该实体元数据首次解析时应用一次。它只能补充表级约束、索引等声明式结构，不应改名或重定义 ORM 映射字段，也不应执行 SQL、访问数据库或承担数据回填。定制后的 `TableWrapper` 直接进入该实体的结构迁移。

## 3. 进阶示例

### 3.1 分页结果

```java
PageResult<UserEntity> page = userRepository.pageQuery(
        Criteria.of().eq("v_name", "alice"),
        PageRequest.of(1, 20),
        Sort.desc("i_age")
);
```

### 3.2 Criteria 进阶（子查询 / RAW / guard）

```java
Criteria c = Criteria.of()
        .inSubQuery("id", SqlSubQuery.of(
                "select id from demo_user where i_age >= :age",
                Map.of("age", 18)
        ))
        .raw(SqlRawCondition.of("i_age <= :maxAge", Map.of("maxAge", 60)));

List<UserEntity> rows = userRepository.query(c, PageRequest.of(1, 20), Sort.desc("i_age"));

RawSqlGuard denyLike = sql -> {
    if (sql.toLowerCase().contains(" like ")) {
        throw new IllegalArgumentException("LIKE not allowed");
    }
};
```

### 3.3 读取部分字段

名录列表、批处理候选扫描和窄字段导出可以只读取所需列。已标注实体可复用现有元数据，
运行时定义的表也可直接使用 `TableMeta.builder(...)`。`queryFields` 自 3.27.0 起提供。

```java
TableMeta table = new EntityMetaResolver().resolve(UserEntity.class).asTableMeta();
RuntimeTableGateway users = RuntimeTableGateway.of(db, table);
List<Map<String, Object>> rows = users.queryFields(
        List.of("id", "name"),
        Criteria.of().gte("age", 18),
        PageRequest.of(1, 50),
        Sort.asc("age"), Sort.asc("id")
);
```

这里的结果键是实体字段名 `id` 和 `name`，`age` 只参与筛选和排序。
在显式 Jdbi 事务中，使用 `RuntimeTableGateway.of(ctx.getOperations(), table)` 读同一事务内的数据。

## 4. 参考

1. 重构指南（DB 直调 / MyBatis-Plus）：[`REFACTOR_GUIDE.md`](REFACTOR_GUIDE.md)
2. Starter 样板：[`../samples/starter-minimal`](../samples/starter-minimal)
3. 用法示例测试：[`../muyun-database-test/src/test/java/net/ximatai/muyun/database/MuYunDatabaseUsageExamplesTestBase.java`](../muyun-database-test/src/test/java/net/ximatai/muyun/database/MuYunDatabaseUsageExamplesTestBase.java)

下一步：

1. 确认稳定契约与失败边界：[`API_CONTRACT.md`](API_CONTRACT.md)
2. 开始存量代码迁移：[`REFACTOR_GUIDE.md`](REFACTOR_GUIDE.md)
