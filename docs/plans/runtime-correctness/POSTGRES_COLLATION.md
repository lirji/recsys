# PostgreSQL 排序规则版本修复设计

2026-12-29 · [总计划](PLAN.md) · 本机开发环境 · [已按方案完成本机切换](RESULT.md)

**建议使用独立新卷，在固定镜像和相同语言环境中初始化，逻辑恢复并验证后再切换。** 保留旧卷及独立备份。当前主库约 14 MB，第二分片约 7.7 MB，适合先演练完整恢复。不能把刷新版本号当作修复。[PostgreSQL 16 的排序规则文档](https://www.postgresql.org/docs/16/sql-altercollation.html)明确说明刷新只更新目录记录，不会检查依赖对象是否已重建。[数据库默认规则有单独的刷新入口](https://www.postgresql.org/docs/16/sql-alterdatabase.html)。

## 已查明的范围

- 实际目标是相邻 `../dev-infra/compose.yaml` 中的服务 `recsys-postgres`，容器 `dev-infra-recsys-postgres-1`，外部卷 `dev-infra-recsys-pgdata` 挂载于 `/var/lib/postgresql/data`。应用栈另有可选数据库定义。不要对共享 `postgres16`、只按端口找到的数据库或其他项目卷操作。
- 当前为 PostgreSQL 16.16、Debian 13、arm64、glibc 2.41。主库安装 vector 0.8.6。上限 1 GiB、`max_connections=500`。本机解析到的镜像为 `pgvector/pgvector@sha256:e6d8e5e37ceb25639628e11ca011b90ff6f2b7beb9c2698b2575f3b0038a4c30`。编排使用可变标签 `pgvector/pgvector:pg16`，旧卷曾记录 2.36，目前无法据此确定当时的镜像或升级时间。
- 5 个可连接库均为 UTF8、libc、`en_US.utf8`，数据库默认排序版本为 **记录 2.36，实际 2.41**。`template0` 不允许连接，版本记录为空。保留其初始状态，遵循 [PostgreSQL 模板库规则](https://www.postgresql.org/docs/16/manage-ag-templatedbs.html)。
- 每个可连接库的 `pg_catalog` 还各有 809 条具名规则版本不一致，libc 2 条、ICU 807 条。针对这些具名规则查询 `pg_depend` 得到 0 条直接依赖。该结果不包括默认规则的隐式使用，不能据此推断索引安全，也不能将 809 当成损坏索引数。

|库|public 普通表 / 索引|直接用默认排序的索引 / 其中唯一|其他证据|
|---|---:|---:|---|
|`recsys`|25 / 63|22 / 8|56 B-tree、5 HNSW、2 GIN。含 `eval_report_name_key`、`idx_bidword_keyword`|
|`recsys_ds1`|4 / 8|1 / 0|`bidword.idx_bidword_keyword`，需独立恢复验证|
|`spicedb`|0 / 0|0 / 0|有显式数据库 ACL。即使无业务表也保留并核对用途|
|`postgres`、`template1`|各 0 / 0|各 0 / 0|检查自定义角色设置、库属性、授权和对象。新集群要验证这两个库及从模板新建的库|

71 个业务索引均标记为 valid、ready、live，未见表达式索引。当前未见物化视图、分区、订阅、自定义表空间、复制槽或未决两阶段事务。结论只适用于本次快照。索引可用标志无法证明物理顺序仍正确。

### 优先验证的 8 个唯一索引

均在主库，已用 `pg_get_indexdef` 逐个核对。先验证旧数据能按目标规则完整建索引，再在演练副本验证相同键被拒绝、不同键被接受。表为空时需要专门的测试数据。

|对象|唯一键及特殊条件|
|---|---|
|`ad_conversion_fact`|`event_id`|
|`ad_uplift_assignment`|两个约束，分别按 `assignment_id` 和 `(request_id, ad_id)`|
|`eval_report`|`name`，核对名称排序、查重及分页|
|`graph_item_embedding`、`multi_interest_item_embedding`|各按 `(model_version, item_id)`|
|`graph_user_embedding`|`(model_version, user_id)`|
|`user_behavior`|部分索引 `uq_behavior_click_exposure` 已包含在 8 个中。键为 `exposure_id`，谓词为 `action='CLICK' AND exposure_id IS NOT NULL`。用点击、其他行为及空值分别覆盖谓词内外|

## P1 只读预检和备份清单

以下只读查询已在本机验证。第一条只需在实例上跑一次，后续查询逐个连接允许连接的库。实施工具还应枚举全部非系统 schema 的对象定义及依赖，不能只把此处 public 汇总作为范围。

```sql
SELECT datname, datallowconn, datistemplate, datlocprovider, datcollate, datctype,
       datcollversion, pg_database_collation_actual_version(oid) AS actual
FROM pg_database ORDER BY datname;

SELECT current_database(), count(*) AS default_indexes,
       count(*) FILTER (WHERE i.indisunique) AS unique_indexes
FROM pg_index i JOIN pg_class t ON t.oid = i.indrelid
WHERE t.relnamespace = 'public'::regnamespace
  AND 'pg_catalog."default"'::regcollation::oid = ANY(i.indcollation);

SELECT t.relname, x.relname, am.amname, i.indisunique,
       pg_get_expr(i.indpred, i.indrelid) AS predicate
FROM pg_index i JOIN pg_class t ON t.oid = i.indrelid
JOIN pg_class x ON x.oid = i.indexrelid JOIN pg_am am ON x.relam = am.oid
WHERE t.relnamespace = 'public'::regnamespace
  AND ('pg_catalog."default"'::regcollation::oid = ANY(i.indcollation)
       OR i.indpred IS NOT NULL)
ORDER BY t.relname, x.relname;

WITH mismatch AS (
  SELECT oid, collnamespace, collprovider FROM pg_collation
  WHERE collversion IS NOT NULL
    AND collversion IS DISTINCT FROM pg_collation_actual_version(oid)
)
SELECT m.collnamespace::regnamespace, m.collprovider,
       count(DISTINCT m.oid) AS rules, count(d.objid) AS direct_dependencies
FROM mismatch m LEFT JOIN pg_depend d
  ON d.refclassid = 'pg_collation'::regclass AND d.refobjid = m.oid
GROUP BY m.collnamespace, m.collprovider;
```

1. 核对容器、镜像架构与摘要、系统标识、数据目录、卷名、网络别名、应用数据源、备用启动入口、可用内存与磁盘。确认能同时留存旧卷、备份、隔离演练卷和最终新卷，盘点真实客户端和写入来源。目标不符、版本或对象清单变化则重新评估。
2. 导出库、schema、所有者、ACL、默认权限、扩展及版本、角色与成员、每库及角色设置、编码、locale、表空间、序列、依赖和对象定义。检查表达式、部分索引、唯一与外键约束、检查约束、生成列、分区路由、物化数据及应用的文本排序、范围和分页。按 OID 识别本实例对象，跨实例对账使用限定名称和定义。
3. 记录每表数量及稳定内容摘要。抽查主库 `item` 9,742 行、`eval_report` 2 行，两库各有 10 个广告主、100 条广告。只作识别环境的参考。最终基线须在封写后重新取得，并包含每个序列的 `last_value` 与 `is_called`。禁止在工单、仓库或日志打印角色口令、令牌与原始业务数据。
4. 使用匹配的 PG16 客户端，备份目录设在受限的仓库外位置，限制权限并校验文件哈希。用 [pg_dumpall --globals-only](https://www.postgresql.org/docs/16/app-pg-dumpall.html) 单独保留全局对象和权限，按敏感数据管理。用 [pg_dump -Fc](https://www.postgresql.org/docs/16/app-pgdump.html) 分库备份 `recsys`、`recsys_ds1`、`spicedb`。管理库和模板库的自定义对象及设置另存清单，有差异就编制专门还原步骤。逐份核对退出码、stderr 和归档目录。在线演练快照不提供跨库同一时点保证，切换只用封写后的最终备份。
5. 不在运行中的卷上做普通文件复制当作一致备份。若额外保留物理副本，须按[文件系统备份要求](https://www.postgresql.org/docs/16/backup-file.html)在干净停库后完整复制或使用经过验证的一致快照。备份可用性由实际还原和对账证明。

## P2 新卷恢复演练

1. 建立独立 Compose 项目、网络和全新外部卷。禁止复用源卷、生产别名或应用网络。优先容器内连接，必要时只绑定临时回环端口。固定验证过的 PG16 + pgvector 镜像摘要、平台、编码、libc provider、`LC_COLLATE` 和 `LC_CTYPE`。以私有凭据和原引导角色初始化，`POSTGRES_DB=postgres`，不挂载 `recsys-offline/sql` 或自动建库、种子脚本。用 [initdb 的语言环境参数](https://www.postgresql.org/docs/16/app-initdb.html)确认新建默认库的实际版本。
2. 核对全局对象恢复清单，跳过引导角色重复创建，逐项恢复角色属性、成员、授权和必要设置。保留原始备份，通过受审查的差异脚本处理已有对象。不要忽略重复错误继续跑。还原前检查归档生成的建库语句，保证没有把旧 `COLLATION_VERSION` 写入新库。
3. 按库用 [pg_restore --create --exit-on-error --dbname=postgres](https://www.postgresql.org/docs/16/app-pgrestore.html) 在空目标中恢复，保留所有者、ACL、库级设置与扩展。若归档建库会带入旧版本，先用 `template0` 为来源按原库属性创建，不指定旧版本，再按清单还原对象和库级元数据。管理库及 `template1` 仅恢复核实过的自定义内容。出现缺扩展、重复键、引用断裂或权限错误即停，保留错误证据，在另一空卷重演。不能自动删行、合并或静默重置序列。
4. 在新实例收集统计信息，逐项完成下表。演练中可在隔离副本验证重复键拒绝、序列后继值、SpiceDB 权限、分页、向量召回及写入链路。含演练写入的卷不直接接管。记录备份、恢复、校验各段实耗和峰值资源，据此确定维护时长和停止条件。

|核验对象|必须通过|
|---|---|
|版本和建库|各允许连接的库记录与实际一致。具名规则异常归零或每条例外均已解释并排除影响。逐库新连接和重启后无相关告警。演练中从 `template1` 新建测试库复查|
|逻辑内容|封写后每表全量行数与规范化内容摘要、序列、角色权限、库设置、扩展、约束、索引定义都对得上。按数字主键或字节序稳定排列，固定时区和空值表示，不依赖旧文本索引排序。对账只输出计数与差异定位|
|索引与文本语义|检查有效、就绪、存活和约束验证状态。对 23 个直接相关索引及补查出的对象逐个登记。新库同一快照内，比较顺序扫描显式排序与索引路径的完整结果、范围边界、分页和唯一性。用 `EXPLAIN` 确认实际路径，排序并列加稳定主键。旧库的历史顺序不作为新规则的正确答案|
|业务链路|含两个分片关键词查询、报表名称唯一性、点击部分唯一索引、向量维度与召回质量、GIN 检索。近似向量索引评估召回与延迟，不要求相同物理图。验证角色正反例、连接池及业务失败状态|

## P3 最终同步与切换

1. 先确认 C3 已稳定，维护窗口、可接受停写时长、保留周期与恢复目标已明确。仅暂停连接该实例的入口、任务、消费者、Outbox、自动重试与管理写入。推荐 GET 也可能写曝光。检查连接、活动及预备事务、业务水位和队列偏移，隔离重新连接的写方。只设置某次会话只读不足以证明封写。达不到封写条件则继续演练，不切换。
2. 全程封写，记录最后一次提交的业务水位，重新生成一致的对象清单、内容摘要、全局和各库备份。用全新最终卷重做 P2，保留原卷与演练卷分离。逐项对账通过后干净关闭原服务和临时目标。记录原服务配置、镜像及卷映射。任何时候同一数据卷只能由一个实例挂载运行。
3. **先解决持久卷映射，再启动应用。** `../dev-infra/compose.yaml` 目前写死旧外部卷名和镜像标签。[dev-local.sh](../../../scripts/dev-local.sh) 也通过显式 `--env-file` 和 `-f` 调用它。建议在相邻仓库的专用服务限定范围内，支持 `RECSYS_PG_VOLUME` 和 `RECSYS_PG_IMAGE`，保留兼容默认值，把核准的新值写到两个启动入口共用的私有配置。若相邻仓库变更不在实施授权范围，先完成备份演练，待持久映射方案确认后再切换。只给单次命令追加覆盖文件会让下次启动回到旧卷。
4. 核对直接 Compose 与脚本两种入口解析的目标、端口、卷、镜像、网络和初始化挂载。以相同服务名仅重建 `recsys-postgres`，限制依赖变更，禁止全栈重建、清理旧卷、`down -v` 或删除其他项目容器。验明实际 PGDATA 为已恢复卷、系统标识与目标一致。复验再次启动仍选中新卷。
5. 入口、消费者与定时任务保持关闭，先从新连接做只读探测和对账，检查日志、两库路由、版本、样本及权限。确认准入后记录开放写入时间，逐批接回服务和工作进程，随后做受控写读、曝光、分片、幂等及队列追平验证。服务启动可能自动写入，最早可能写入的时刻即为回退分界。

## P4 回退与预防

- **开放写入前**，目标恢复或只读验收失败，保持封写、隔离新卷、恢复原映射并验明源卷未变。原环境仍有版本差异。优先用已验证且与旧规则匹配的原镜像，无法确认安全时维持隔离继续修复，不把重新挂回旧卷描述成修复成功。
- **开放写入后或无法证明没有新写入时**，先再次封写，保留两卷、故障时备份及消息水位。以最新权威数据为准，优先向前修复。若必须迁回，先在独立实例恢复最新一致快照或逐笔补齐变更并核对事件、序列、在途义务与权限。确认恢复点和数据完整后才允许恢复服务，禁止直接把客户端指向过时旧卷。
- 拟在本仓 `scripts/` 增加默认只读检查工具和单独的隔离恢复演练入口。输出脱敏的实例标识、镜像、库版本、依赖、状态和差异，遇到错误返回非零。升级前后执行检查，运行手册记录服务归属、目标摘要、回退和旧卷保留时间。旧卷清理由单独的保留策略管理，本次不删除。
- **备选原地修复**仅在不能换卷并且已确认全部依赖时采用。先完成可恢复备份及隔离演练，在维护窗口逐库重建排序相关对象，包括非索引依赖，复核约束与结果后才分别处理默认规则 `ALTER DATABASE … REFRESH COLLATION VERSION` 及必要具名规则 `ALTER COLLATION … REFRESH VERSION`。逐项审查标识符、锁和耗时。按 [REINDEX 文档](https://www.postgresql.org/docs/16/sql-reindex.html)，数据库级操作限当前库、不能包在事务块内，且不覆盖系统目录。全库重建还会额外处理向量等索引。不对系统规则批量改版本或修改 `template0`。
