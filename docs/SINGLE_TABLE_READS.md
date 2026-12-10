# 单表投影、游标、批量键和聚合

`SimpleEntityManager` 面向注解实体，`RuntimeTableGateway.of(operations, tableMeta)` 面向运行时表。两者共用单表读取计划和 `Criteria` 编译器。普通分页继续使用 `PageRequest` 和 `Sort`，`PageResult` 的记录和计数使用同一份过滤条件。需要跨语句一致性时，使用项目的事务入口和数据库提供的合适隔离级别。

## 字段投影和游标

```java
var fields = List.of("id", "name");
var criteria = Criteria.of().eq("tenantId", tenantId);
var page = manager.queryFields(Customer.class, fields, criteria, PageRequest.of(1, 100), Sort.asc("name"));

SeekCursor after = checkpointStore.load();
do {
    var batch = manager.seekFields(Customer.class, fields, criteria, 500, after, Sort.asc("name"));
    if (batch.records().isEmpty()) {
        break;
    }
    exportSink.write(batch.records());
    after = batch.nextCursor();
    checkpointStore.save(after);
    if (!batch.hasMore()) {
        break;
    }
} while (true);
```

运行时表使用 `gateway.queryFields(fields, criteria, pageRequest, sorts)` 和 `gateway.seekFields(fields, criteria, limit, after, sorts)`。使用 `seek` 可返回完整实体或运行时 Map。投影仅接受元数据里的逻辑字段名，每行按传入顺序返回字段，保留选中的 NULL。条件和排序也可以使用列名，并可以引用投影之外的字段。

- 游标需要一个映射到数据库实际主键的非空单列 ID。未指定排序时使用主键升序。排序未包含主键时，追加主键升序作为同值时的排序依据。显式指定的主键方向保持不变。游标的所有排序字段统一将 NULL 排到末尾，适用于升序和降序。字符串排序使用数据库列的排序规则。
- PostgreSQL 在同一语句内检查表的继承结构。普通 `INHERITS` 父表的主键约束无法覆盖后代表的行，因此 `seek` 和 `seekFields` 在首批及续读时均抛出 `INVALID_MAPPING`，即使条件会排除所有行。原生分区表可使用父表上实际声明的单列主键。
- `after = null` 从首批读取。每次选择严格位于游标之后的行，通过读取至多 `limit + 1` 行确定 `hasMore`，无需 count。投影查询在 SQL 中补充缺少的排序列和 ID，调用方收到的 Map 只包含请求的字段。末批仍有 `nextCursor`，空批的游标为 `null`。
- `SeekCursor` 保存限定表名、实际列与方向，以及最后一行的 JDBC 排序值。可以保存并重建该 record，存储格式由调用方选择，恢复时应保留值的类型、精度和 NULL。切换表或更改有效排序会拒绝旧游标。调用方应为同一导出保留原 `Criteria`、租户和数据源，并把这些上下文纳入业务检查点。末行已删除时，可以直接用原排序值续读。
- 每一批反映该次查询可见的数据。读到游标后再被移到游标之前的行可能被跳过，已导出后被移到游标之后的行可能再次被读到。并发插入只有在查询可见且位于游标之后才会被后续批次读取。需要固定集合时，可在合适的数据库快照内完成扫描，或由业务冻结数据及排序键。需要失败重试时，将输出与检查点原子提交，或按业务键实现幂等。

## 批量按键读取

```java
var scope = Criteria.of().eq("tenantId", tenantId);
var customers = manager.findByKeys(Customer.class, "customerCode", codes, scope, 200);
var names = manager.findFieldsByKeys(Customer.class, "customerCode", codes, List.of("name"), scope, 200);
var details = orderGateway.groupFieldsByKeys("customerId", customerIds, List.of("orderNo", "amount"), scope, 200);
```

静态和运行时入口均提供 `findByKeys`、`findFieldsByKeys`、`groupByKeys`、`groupFieldsByKeys`。键可以是逻辑字段名或列名，值按字段转换器绑定，并用数据库列的相等语义匹配。批量查询支持数值、文本、布尔、时间和数据库原生 UUID 等标量键。

- 重复输入按 Java 键相等规则折叠，保留首次出现的顺序。空输入返回空 Map，数据库不执行读取 SQL。NULL 键和非正数分块大小会被拒绝。根据实际数据库的语句参数限制和结果大小选择分块大小。
- 唯一键方法省略缺失的键，过滤后某个键匹配多行时抛出 `OrmException`。业务应通过主键或唯一约束确保键唯一。分组方法保留所有请求键，缺失时给出空列表，组内按映射的主键升序返回。两类方法均支持额外 `Criteria`。
- 每个非空分块发送一条 SQL，目标表只出现在一个 `FROM` 中。数据库用列与绑定值的等值条件筛选记录，再为每条命中记录返回其对应的所有输入位置。按 Java 相等规则不同、但按数据库规则等值的键分别收到结果。投影只读取请求字段、内部输入位置及分组时需要的主键，返回时丢弃内部列。
- 每个键在过滤和位置表达式中各绑定一次，`Criteria` 参数只绑定一组。分块限制每次查询的键数，调用方仍会收到完整结果，单个外键关联的记录数由数据决定。

## HAVING、排序和分页

```java
var ranked = AggregateQuery.builder()
    .groupBy("customerId")
    .sum("amount", "total")
    .count("rowCount")
    .having("total", AggregateHaving.Operator.GE, new BigDecimal("100.00"))
    .orderBy(Sort.desc("total"))
    .build();

var page = orderGateway.pageAggregate(scope, ranked, PageRequest.of(1, 25));
var groupCount = page.getTotal();
```

- `Criteria` 应用于聚合前的记录。多个 `having` 条件按 AND 连接，针对已投影的组键或指标，支持普通比较和显式 NULL 判断。COUNT、SUM、AVG 的 HAVING 阈值使用 `Number`，金额使用 `BigDecimal`。COUNT 返回 `Long`，SUM 和 AVG 返回 `BigDecimal`，没有非 NULL 值时保留 NULL。
- 指标和组键都可用于 `orderBy`。排序中的 NULL 放在末尾，尚未参与排序的组键会补充为升序，以便相同指标值稳定分页。两参数构造器和原有 `AggregateQuery.of/groupBy` 用法仍可使用。使用 Java record pattern 解构 `AggregateQuery` 的源码需要适配新增的三个组件。
- `aggregateResult` 单次查询返回聚合结果。可在构建时调用 `top(n)` 取得前 N 组。`pageAggregate` 的 total 统计通过 WHERE 与 HAVING 的组数，配置过 `top(n)` 时总数和分页都限定在前 N 组内。没有 GROUP BY 时，全表聚合至多返回一组，HAVING 可排除这一组。
- API 只接受元数据字段、已声明的输出名称和绑定参数。跨表聚合、窗口函数和需要任意布尔表达式的 HAVING 可使用显式 SQL。

投影导出的读取上限及批量查键的执行计划见[性能基线](PERFORMANCE_BASELINE.md#单表读取验证)。
