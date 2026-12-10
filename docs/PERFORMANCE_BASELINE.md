# 性能基线

用于发布前固定记录 `muyun-database` 的性能基线，重点覆盖单表高频操作与并发 upsert 场景。

## 1. 测试环境模板

1. 日期：
2. 版本（git commit/tag）：
3. 数据库（MySQL/PostgreSQL）：
4. 机器规格（CPU/内存）：
5. JVM 参数：

## 2. 场景与指标

### 2.1 单表 CRUD 与查询（EntityDao）

#### MySQL

| 场景 | 并发 | 吞吐 (ops/s) | P50 (ms) | P95 (ms) | P99 (ms) |
| --- | --- | ---: | ---: | ---: | ---: |
| insert | 1 |  |  |  |  |
| update | 1 |  |  |  |  |
| query | 1 |  |  |  |  |
| pageQuery | 1 |  |  |  |  |
| count | 1 |  |  |  |  |

#### PostgreSQL

| 场景 | 并发 | 吞吐 (ops/s) | P50 (ms) | P95 (ms) | P99 (ms) |
| --- | --- | ---: | ---: | ---: | ---: |
| insert | 1 |  |  |  |  |
| update | 1 |  |  |  |  |
| query | 1 |  |  |  |  |
| pageQuery | 1 |  |  |  |  |
| count | 1 |  |  |  |  |

### 2.2 并发 atomic upsert

#### MySQL

| 场景 | 并发 | 总请求 | 错误数 | 吞吐 (ops/s) | P95 (ms) | P99 (ms) |
| --- | --- | ---: | ---: | ---: | ---: | ---: |
| same-pk contention | 12 |  |  |  |  |  |
| high contention | 24 |  |  |  |  |  |

#### PostgreSQL

| 场景 | 并发 | 总请求 | 错误数 | 吞吐 (ops/s) | P95 (ms) | P99 (ms) |
| --- | --- | ---: | ---: | ---: | ---: | ---: |
| same-pk contention | 12 |  |  |  |  |  |
| high contention | 24 |  |  |  |  |  |

## 3. 语义校验

1. same-pk 并发写后，目标主键仅保留单行。
2. 无数据库唯一约束异常泄漏到业务层（或在预期范围内有清晰处理）。
3. 回归执行期间无连接泄漏。

## 4. 发布门槛建议

1. 与上个稳定版本相比：
   - 吞吐下降不超过 10%
   - P95/P99 回归不超过 15%
2. 并发语义校验必须全部通过。

## 5. 结果归档

1. 报告文件命名：`perf-baseline-YYYYMMDD.md`
2. 存放路径：`docs/perf-history/`

## 单表读取验证

在投影导出回归中，1,025 行按每批 128 行读取，共执行 9 条查询。单次 JDBC 返回最多 129 行，包含判断是否还有下一批所需的一行。SQL 只取业务字段和游标排序列，省去每行 8 KiB 的载荷。

### 批量键查询的扫描成本

[测量脚本](../scripts/measure-batch-key-reads.py)使用 50,000 行、32 个整型键的一个分块、额外的 `visible = 0` 条件和 128 字符投影。两种 SQL 都返回 32 行。脚本分别在创建键索引前后测量，使用内联整型键复现有绑定参数的查询形状。

| 数据库 | 无查找键索引 | 有查找键索引 |
| --- | --- | --- |
| PostgreSQL 17.11 | 顺序扫描节点 32 → 1，共享缓冲命中 34,048 → 1,064 | 32 个独立索引扫描 → 32 个位图索引探测及一次位图堆扫描，共享缓冲访问次数均为 96（含命中和读取） |
| MySQL 5.7.34、8.0.44 | `ALL` 访问 32 → 1，`Handler_read_rnd_next` 1,600,032 → 50,001（含表扫描结束时的读取请求） | 32 个 `ref` 访问 → 1 个 `range` 访问，`Handler_read_key` 和 `Handler_read_next` 前后各为 32 |

在空的临时容器中执行以下命令。MySQL 容器用测试专用密码 `benchmy` 启动，分别选用 `mysql:5.7.34` 或 `mysql:8.0`。在 ARM 主机上运行 MySQL 5.7 镜像时可使用 `--platform linux/amd64`。

```sh
python3 scripts/measure-batch-key-reads.py postgres | docker exec -i batch-bench-pg psql -X -qAt -v ON_ERROR_STOP=1 -U postgres
python3 scripts/measure-batch-key-reads.py mysql | docker exec -i -e MYSQL_PWD=benchmy batch-bench-mysql mysql -uroot -N
```

PostgreSQL 以 `EXPLAIN (ANALYZE, BUFFERS)` 统计访问，MySQL 对每条语句记录 `EXPLAIN` 及同会话的 Handler 计数。这些数字衡量该数据分布下的扫描和索引访问。匹配位置仍需逐键比较，键的选择性、分块大小和执行计划都会影响耗时。
