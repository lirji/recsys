# 控制台追踪、时序和事件接入

本目录的 [V001](V001__observation.sql) 在控制台主 PostgreSQL 上由部署方按版本和摘要安装。应用不自动建表，也不提供公开的数据导入接口。先在隔离环境使用新 schema，配置独立数据库角色。控制台只读外部来源表，获准写信号、时隙、事件、命令、时间线与审计。外部发布和日志导入角色不能改动处置状态。生产留存与清理责任须先由数据负责人确认。

## 依赖与开关

原有 /alerts、/system/metrics 等快照不依赖此迁移。新入口只允许可信网关传递的 ADMIN，经 ResourceAccess 对当前请求重新判权。必须固定单一组织与环境，显式配置 recsys.integration.scope，使用独立内部凭据，并接通受控授权服务。表中的 scope 使用同一部署值。授权资源 ID 使用 v1/<scope>/<资源标识 UTF-8 的无填充 Base64URL>，由 ResourceAccess.objectId 统一编码。不得将组织名从请求参数传入。

下列配置均位于 recsys.console.observation，布尔项默认 false。客户端构建键见 [联调清单](../../../../../../docs/plans/console-renewal/INTERFACES.md)。只在对应授权和数据就绪后打开。

|键|作用和资源权限|
|---|---|
|traces、tempo-url|追踪读取，要求 observation 的 traces 对象有 view，并对清单中每个 trace_resource 的 service/resource 有 view|
|series、queries|历史指标，要求 metric 的 service-metric 有 view。queries 仅接受部署侧受控模板，使用 recsys.console.metrics.prometheus-url|
|incidents、checks|事件列表、详情与原命令查询。checks 为最多 32 个稳定检查键，例如 service:recsys-rec-engine、latency、data-quality。incident 的检查键对象需有 view。回查还要求命令原主体|
|collect|依赖 incidents，每分钟采集一次。服务读取诊断快照并按分钟去重，不收集诊断原文。检查键变化会产生新事件范围|
|actions|依赖 incidents，当前操作者必须在 obs_duty 当班，并有对应 claim、transfer、resolve 权限。关闭后保留历史查询|
|logs、summaries|依赖 incidents、logs 权限和有效来源。summaries 为摘要分类码到受控文案的映射。过滤或查看追踪号另需 log_trace|

## 受信输入

- **I1。** 采集方在完成追踪后写 obs_trace，expires_at 不得晚于 Tempo 的留存截止。trace_id、root_id 和 manifest 的键分别为小写十六进制追踪号与调用段号。start_ns 和 end_ns 包含所有段。manifest 由业务归属和模板字典生成，不能复制用户输入、原始路径或任意标签。单段索引示例如下。

```json
{
  "1111111111111111": {
    "service": "engine",
    "resource": "resource-7",
    "operation": "GET /api/items/{id}",
    "startNs": "1700000000000000000"
  }
}
```

服务按索引时间向固定 Tempo 请求 /api/traces/{traceId} 的 JSON，支持 batches/resourceSpans 与 scopeSpans/instrumentationLibrarySpans。逐段核对标识、服务、开始时间、时窗和清单完整性，校验后才裁剪 300 段。跨范围统一隐藏，缺失来源及不完整响应不返回已验证的调用树。追踪和指标各有独立 4 并发、2 秒和 2 MiB 上限，禁止跟随重定向。

- **I2。** queries 键为 recommendation 或 ads 与指标名以短横线拼接，例如 recommendation-p99。含大写的 errorRate 使用保留大小写的 Map 配置。模板需限定同一环境、服务和口径，返回单序列，时延用毫秒。建议从以下模板开始验证，另由服务负责人确认错误分类、饱和池及容量。缺少模板返回 503。

```yaml
recsys:
  console:
    observation:
      queries:
        recommendation-p99: '1000 * histogram_quantile(0.99, sum by (le) (rate(recsys_recommend_duration_seconds_bucket[5m])))'
        ads-qps: 'sum(rate(recsys_ad_duration_seconds_count[1m]))'
```

发布流水线向 obs_release 写实际成功时间，质量负责人将已批准且周期完整的同口径分母、分子和目标写入 obs_slo。仅在展示窗口内选择已结束的最近目标周期，观测点覆盖率不满足最低要求时隐藏目标。发布源同步完成后刷新 obs_feed，source 为 release，resource 为服务代号。未确认或过期时查询失败，不把缺失的来源解释成空窗。

- **I4。** obs_duty 的 member_id 是候选代号，actor 对应网关认证主体，label 是批准的脱敏显示名。移交时按候选代号重新解析，并以实际主体排除原处理人。日志系统向 obs_log 投影已经核对事件归属的服务名、级别、摘要代号和可选追踪号，禁止原文。刷新 obs_feed 时 source 为 logs，resource 为检查键。失效后隐藏日志入口。查询仅返回事件观测区间与请求窗口重叠的记录。Redis 存放五分钟分页快照，同一主体最多三份，每份最多 5000 个引用。过期、换身份和修改筛选需从第一页重新查询。

## 隔离验证与撤回

仓库根目录执行下列命令。需要 Docker，须确认没有跳过用例。

```sh
mvn -B -pl recsys-console -am test -Dtest=ObservationPostgresTest -Dsurefire.failIfNoSpecifiedTests=false
```

测试使用临时 PostgreSQL 与 Redis，HTTP 回环返回合成响应，权限平台与诊断信号使用替身。未覆盖真实 Casdoor、授权平台、Tempo、Grafana、Prometheus、日志和生产采样。先关闭 actions，再按需停止 collect、logs、traces 和 series。保留 incidents、原检查键及未决命令所需查询权限，核对原编号与时间线后再安排后续处理，禁止以删表或重发代替核对。
