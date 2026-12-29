# I6 实验版本与 A/B 历史绑定

五个接口沿用[接口清单](INTERFACES.md)和[设计](BACKEND_DESIGN.md#i6-实验版本和报表)。全部开关默认关闭。每个 `recsys.integration.scope` 只对应一个组织的一套实验配置。三个服务使用相同范围和 PostgreSQL 主库。分库部署需先解决一致读取和发布事务，不能直接启用。

## 先准备

1. 在隔离环境按顺序执行[引擎迁移](../../../recsys-rec-engine/src/main/resources/db/experiment-version/V001__experiment_version.sql)和[离线迁移](../../../recsys-offline/src/main/resources/db/ab-report-context/V001__ab_report_context.sql)。按 PostgreSQL 16 验证。旧 `eval_report` 仍由 `publish-reports` 自举。迁移脚本仅执行一次。
2. 管理面启用网关身份、非默认内部密钥和强一致资源授权。资源类型 `experiment`、ID `v1/<scope>/Y3VycmVudA` 要求 `view`，提交另要求对应 `apply`、`clear` 或 `rollback`。报表查询同时检查 `report` 的 `v1/<scope>/<文件名的无填充 Base64URL>` 的 `view`。仅原主体可查原号。
3. 数据库按服务分权。引擎可读版本、命令和指针，新增版本、命令、心跳、读取审计，指针仅更新版本号和序号。首版初始化才需新增指针。成员清单、写准入由发布管理员管理。离线只读 `experiment_effective_v1`，管理报表、运行与片段。控制台读取 `eval_report`、`ab_report_context_v1` 并追加 `ab_report_context_audit`。审计表的写入角色还需对应序列的使用权。版本、命令、已发布运行及片段禁止任意更新或删除。
4. 升级全部报表发布器，预留 `ab-report-bound-` 文件前缀。旧发布器可能把受管文件发布成普通报表。新发布器在未配置绑定时拒绝该前缀。核对行为来源、会话时区、目录权限和回退 CSV 副本的一致性。

## 切换引擎

1. 先封旧实验写流量，排空在途写和未冻结的旧混排交付，停止 Redis 直写及热刷新。对照每个实例的静态层、变体顺序、参数、盐、权重及 Redis 原始覆盖。在独占副本验证导入前后固定用户的分桶和广告选择。排除全部旧节点之后才切换接流。旧节点尚可接流时禁止登记证明区间。
2. 一台无流量实例设置 `recsys.experiment.versions.enabled=true`、`recsys.experiment.versions.instance` 为唯一实例标识、`recsys.experiment.versions.bootstrap=true`。仅无指针时读取静态基线与 Redis 原始覆盖并在主库建立第一版。无法读 Redis、未知覆盖、歧义键或非法权重会阻止导入。禁用 bootstrap 后再启用其余节点，每个实例使用独立标识。版本模式的旧 GET 从主库读取，三个旧 POST 和 DELETE 均拒绝。
3. 核对当前版本和最近 200 版，比较首次快照、固定用户分桶、旧缓存隔离和混排恢复。再打开 `recsys.experiment.versions.commands=true`，由管理员仅对目标范围设置 `experiment_head.writable=true`。前端先开放 `experiment-versions`，随后开放 `experiment-commands`。配置权威切换后不会重新读取 Redis 拼接旧版本。
4. 命令体使用 UUID `commandId`、读取到的 `expectedVersion` 和动作。相同原号只复用相同主体和意图，版本冲突返回 409 并保留拒绝回执。超时按原号查终态，再读当前版本。停写先关闭数据库写准入，再关 commands，保留版本和原号读取。回滚向前追加版本。旧二进制回退必须另行封写、无损还原基线与覆盖、排空新版本交付并重新核对分桶后再切流。

## 证明和发布

- 以受控发布记录和实际路由交集为依据，由运维登记经核实的完整接流清单 `experiment_membership`。每个批次包含范围、唯一 UUID、实例标识数组、起止 UTC 毫秒及最大有效间隔（例如 15000 毫秒）。人员无法证明时保留空档。成员变化须另起批次，禁止重叠或复用实例标识并发接流。当前未自动读取网关路由，未上报心跳的旧节点只能依靠发布流程排除。
- 启动和每轮约 5 秒刷新后按数据库时间记录心跳。相同版本、启动 ID 和实例的相邻点在最大间隔内才计入，清单重叠或出现未登记心跳时整批留空。按同一版本取所有成员交集，最后一点不外推。刷新失败保留进程内旧快照，缺失超过容忍间隔时断开证明。上线前按实例数估算每日新增心跳（每实例约 1.7 万条），验证视图查询耗时和归档策略。历史版本需覆盖全部未完成交付，禁止直接清表。
- 离线启用 `recsys.offline.experiment-context.enabled=true` 并指定与行为库一致的 `recsys.offline.experiment-context.zone`（如 `Asia/Shanghai`）。`ab-report` 使用明确 `--since` 和可选 `--until`，支持本地 ISO 日期或毫秒精度日期时间。缺上界时固定数据库事务时刻，拒绝歧义时间、未来上界和空窗。缺下界时保留旧格式，不能绑定。CUPED 前置天数单独记录。
- 统计和片段冻结共用一致读事务，按左闭右开窗口裁剪。超过 100 段或文件超过 4 MiB 时拆分统计窗口。目录须支持同目录硬链接。成品文件名含唯一运行号，提交后才公开。执行 `publish-reports` 时按原摘要恢复待发文件（每轮最多 10 个），逐文件提交结构化数据和绑定。冲突文件须隔离检查，禁止覆盖后重试。
- 控制台启用 `recsys.console.experiment-context.enabled=true`，确认 `recsys.console.eval-dir` 指向可信只读副本后开放前端 `experiment-history`。同名回退文件摘要不符返回 409，无绑定返回 404，已知运行没有可信片段返回空数组。冻结后不重算旧报表。片段描述新分桶使用的配置，延迟点击与历史交付重放仍可能来自更早的决策。

## 验证

仓库根目录运行以下命令。需要 JDK 21、Maven 依赖和可用 Docker。

```sh
mvn -o -pl recsys-rec-engine,recsys-offline,recsys-console -am test \
  -Dtest='Experiment*Test,AbReportJobTest,ReportPublicationPostgresTest,NaturalCandidatesTest,FeedDeliveryPostgresTest' \
  -Dsurefire.failIfNoSpecifiedTests=false
```

实机放量前再用独立管理员与无权限账号测试撤权、旧写拒绝及原号查回。用两台实例错峰切换，比较实际路由、观测点与报表空档。在一次正式发布后改变当前配置并重读原报表，逐段比较冻结快照。验证数据库短暂不可用、进程重启、文件丢失和同名异内容时均不会把当前配置填进历史。
