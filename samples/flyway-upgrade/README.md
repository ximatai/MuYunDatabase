# Flyway 历史数据升级样例

在现有的空 PostgreSQL schema 或 MySQL database 中运行，使用 JDK 21 和仓库 Gradle wrapper。样例将依赖限定在本 Gradle 子项目。Flyway 管理 `upgrade_customer` 和 `flyway_schema_history`。到达版本 4 后，样例运行 MuYun 的结构 dry-run，计划为空才报告成功。

在仓库根目录设置连接环境变量。PostgreSQL 用目标 schema，例如 `public`，MySQL 用 JDBC URL 中的 database 名。所有并发启动实例使用一致的 schema 名称。

```sh
export UPGRADE_JDBC_URL=jdbc:postgresql://localhost:5432/upgrade_demo
export UPGRADE_USER=upgrade_user
export UPGRADE_SCHEMA=public
# 从本地密钥或部署环境设置 UPGRADE_PASSWORD
./gradlew :flyway-upgrade-sample:run --args='plan'
./gradlew :flyway-upgrade-sample:run --args='migrate 1'
```

在实验库中填入两条旧数据。

```sql
insert into upgrade_customer (id, legacy_status)
values (1, 'VIP'), (2, 'REGULAR');
```

```sh
./gradlew :flyway-upgrade-sample:run --args='plan'
./gradlew :flyway-upgrade-sample:run --args='migrate'
./gradlew :flyway-upgrade-sample:run --args='migrate'
```

`plan [版本]` 校验历史与脚本后打印各版本的状态、文件名和 checksum。`migrate [版本]` 默认以版本 4 为目标，通过验证后按版本顺序执行。版本 2 新增可空的 `tier`，版本 3 将已有的 VIP 回填为 `gold`，其它记录回填为 `standard`，版本 4 收紧为 NOT NULL。重复执行应报告 0 条迁移。目标版本低于数据库版本会失败。

```sql
select id, legacy_status, tier from upgrade_customer order by id;
select version, script, checksum, success
from flyway_schema_history
where version is not null
order by installed_rank;
```

样例通过独立 JDBC 会话持有 PostgreSQL advisory lock 或 MySQL named lock，覆盖迁移前检查、Flyway 应用版本和应用前结构预检。实例最多等待 30 秒获取锁。会话结束即释放锁。使用样例入口的实例共享部署锁，Flyway 也会锁定它管理的历史表。在部署期间通过其他入口执行脚本或修复历史时，需按同一发布流程串行操作。

Flyway 以数据库中的历史记录核对脚本校验和。已成功的脚本应保持原样，新变更通过更高版本提交。样例关闭自动 baseline。当接入曾由其他工具维护的非空库时，先检查现存结构、数据和版本对应关系，再用 Flyway 显式 baseline。基线版本需要与真实已部署状态相符。 [Flyway schema history](https://documentation.red-gate.com/flyway/flyway-concepts/migrations/flyway-schema-history-table)

## 失败与恢复演练

1. 从示例的 V1 开始填入旧数据，分别执行 `migrate 2` 和 `migrate 3`。检查 V2 的 NULL 记录及 V3 的回填结果。
2. 模拟尚未升级的写入方，执行 `insert into upgrade_customer (id, legacy_status) values (3, 'VIP')`，然后执行 `migrate 4`。Flyway 应报告 `V4__require_tier.sql`、失败语句和数据库错误。
3. 停止旧写入方，确认历史中成功的 V1 至 V3 和仍为 NULL 的行。补齐失败前置条件，例如将测试记录 3 的 `tier` 回填为 `gold`。
4. PostgreSQL 在此样例中回滚 V4 的事务，确认 V4 仍为待执行后重试。MySQL 会留下失败的 V4 历史条目，先确认实际结构和数据、处理已生效的 DDL，再使用与部署相同的脚本位置和 history 配置执行 Flyway `repair`。核对 `repair` 只移除了预期的失败记录，然后重试。
5. 如果校验报已成功脚本的 checksum 改变，恢复当初部署的脚本。如果差异出现在已经执行过的环境，安排新的版本纠正。 [Flyway repair](https://documentation.red-gate.com/flyway/reference/commands/repair)

已确认 MySQL 的数据和结构满足重试条件后，可用与样例相同版本的 Flyway CLI 修复历史。应在暂停同一 schema 的部署任务时执行。

```sh
FLYWAY_URL="$UPGRADE_JDBC_URL" FLYWAY_USER="$UPGRADE_USER" FLYWAY_PASSWORD="$UPGRADE_PASSWORD" \
  flyway -defaultSchema="$UPGRADE_SCHEMA" \
  -locations=filesystem:samples/flyway-upgrade/src/main/resources/db/upgrade/common,filesystem:samples/flyway-upgrade/src/main/resources/db/upgrade/mysql \
  repair
./gradlew :flyway-upgrade-sample:run --args='migrate 4'
```

集成测试会在 PostgreSQL 17 和 MySQL 8 上验证同一条链路，含并发启动、重复部署、脚本篡改及失败恢复。

```sh
./gradlew :flyway-upgrade-sample:test
```

MuYun 的发现与执行契约见 [表结构规划与 Flyway 升级](../../docs/SCHEMA_PLANNING_AND_FLYWAY.md)。
