# 修复后的待办与优化顺序

2026-12-29 · [两项修复计划](PLAN.md) · 应用基线 `5ca598e6` · 本机 Docker 与仓库核对

本页记录排期建议。先处理缓存与排序版本，两项分开验收。以下事项按依赖安排，保留既有审批与默认关闭策略，未在本轮执行。

后续实施请从[改造方案与顺序](FOLLOW_UP_PLAN.md)和[详细设计](FOLLOW_UP_DESIGN.md)进入。以下为修复前快照，缓存、数据库和 Docker 已另行验收。

## 当前进度

- 本机可见 18 个项目容器，9 个应用镜像均为 `rev-5ca598e6bf7d`，另有 4 个基础组件、5 个观测组件。Prometheus 的 8 个应用抓取目标均为 up，Tempo 就绪。上次部署已检查本机 Grafana 面板和测试追踪。仍需验证授权后的真实查询、追踪归属和数据完整性。
- 对照[接口清单](../console-renewal/INTERFACES.md)和[B1～B5 交付记录](../console-renewal/BACKEND_RESULT.md)，17 个 HTTP 操作已有服务端实现，含 14 个 GET 和 3 个 POST。隔离联调用过临时库、合成批次和授权替身。本机网关当前关闭安全与 Casdoor，广告资源授权为 disabled，不能据此验收真实权限。
- 主库 `public` 未见 `obs_trace`、`obs_incident`、`catalog_shard_control`、`experiment_head`、`ab_report_run`、`experience_policy`。这些代表表只用于确定本机联调准备程度，不推断其他环境。不能只开页面入口或直接批量执行迁移。
- 旧[路线清单](../../07-后续路线执行清单.md#L216)和[历史 QA](../../qa/a5-r7-a6-full-flow-0901-1049/QA_REPORT.md)记录了早期缺口。后续已覆盖部分浏览器和故障场景。下表区分新增工作与待复验工作，避免按旧快照重复实现。

## 第一批　恢复可重复部署与可诊断性

|事项|证据与影响|下一步和通过条件|
|---|---|---|
|部署配置可复现|本机有未入库的 Compose 覆盖文件和未提交的项目名、基础设施 `--wait` 变更。干净检出不保证复现相同项目、端口、JVM 和启动顺序|先厘清原有改动归属。补可复用的非敏感部署参数和检查步骤。两次启动核对镜像、项目名、数据卷、回环绑定、健康状态、Nacos 注册集合。优先保证数据库不会挂回旧卷|
|联调开关传递|[前端 Dockerfile](../../../console/Dockerfile#L10) 已声明 `VITE_CONSOLE_FEATURES`、`VITE_CONSOLE_BUILD`、`VITE_EXPERIENCE_SAMPLE_RATE`、`VITE_GRAFANA_URL`。[应用编排](../../../docker/docker-compose.yml) 的前端构建仅传认证相关参数。后端也需核对环境变量、静态配置和 Nacos 的实际优先级|补一套默认关闭、逐项启用的联调配置。构建后确认静态资源，启动后逐实例核对路由、资源范围与读写资格。先开授权只读，未获批时发送率保持零|
|推荐冷启动与容量|Prometheus 观测到 `recsys_recommend_empty_total{stage="recall"}=4`。这是进程累计值，无法直接归因于缓存或预热|分别记录首次启动、依赖就绪、首次请求、热缓存和失效时的候选量、各路超时、回源量、拒绝率、P95/P99。对固定样本区分真空集、下游未就绪与预算耗尽。确认瓶颈后再决定是否预热|
|交互后缓存新鲜度|[缓存命中](../../../recsys-rec-engine/src/main/java/com/recsys/recengine/RecommendOrchestrator.java#L185)先于[已看过滤](../../../recsys-rec-engine/src/main/java/com/recsys/recengine/RecommendOrchestrator.java#L248)。同一用户点击后，短时间内仍可能看到旧结果|用已生效正反馈和纯曝光作对照，测量 300 秒 TTL 内的重复率。先确认业务容忍时间，再决定是否按反馈版本失效。保留全量已看时的原有回退策略，禁止重写历史交付|
|测试稳定性与真实浏览器闭环|B1～B5 的分段报告共 1,713 项通过、9 项跳过。召回时限与计费等锁曾需复验。[浏览器验证](../console-renewal/RESULT.md)已覆盖部分隔离及真实链路|检查当前提交 CI 终态、跳过原因及慢测试时序，固定资源条件复跑。复用[自然](../../../scripts/test-natural-exposure.py)、[混排](../../../scripts/test-feed-exposure.py)、[沙箱](../../../scripts/test-sandbox-exposure.py)与[对账](../../../scripts/test-sandbox-reconciliation.py)脚本，补同一测试用户从浏览器到网关、引擎、行为、数据库、Redis 及实际消费的关联证据。覆盖重试和重复曝光|

## 第二批　B1～B5 环境验收

|顺序|仍需落实|完成标准|
|---|---|---|
|1 · B1 真实权限|隔离范围、真实 Casdoor、内部凭据、权限服务和组织关系。相邻仓库 `docs/recsys-integration.md` 曾记录 SpiceDB 有 9 张表，本次专用实例该库 public 为 0 张|先核实权限服务实际数据源和迁移历史，排除连错实例。验证登录、跨组织拒绝、撤权、绕过网关、依赖故障与审计。既有关系来源不明时不自动建库或灌入授权|
|2 · B2 观测只读|按[观测手册](../../../recsys-console/src/main/resources/db/observation/README.md)安装已审核的版本化迁移，接可信追踪归属、Tempo、Prometheus、发布与 SLO、脱敏日志、值班投影和 Grafana 链接|同一 trace 逐段核对权限、时间、脱敏与缺失状态。越权不可见，数据源中断不能展示为零故障。事件写入留到 B4|
|3 · B3 目录与实验只读|按[目录手册](../console-renewal/CATALOG.md)核对双分片分页与授权集合完整性。按[实验手册](../console-renewal/EXPERIMENT.md)核对冻结版本、真实接流成员与心跳、生效区间、历史报表摘要|模拟名单变化、旧节点、断心跳、版本切换及回滚。无法证明的窗口留空。配置生效证据和实际交付归因分开核验。跨分片无漏重、无越权|
|4 · B4 分域开放可靠写|网关与所有可达实例强制命令头，核对目录 writer、Kafka、投影及恢复进程。事件、实验、目录分别演练|缺头拒绝、相同命令重放、意图冲突、并发冲突、丢响应、分片故障、滚动切换和停写后原号查询均有证据。未决命令由恢复实例完成，旧节点不能绕过|
|5 · B5 体验数据审批|按[体验政策](../console-renewal/BACKEND_RESULT.md#i3-审批停收与保留)确认单组织、构建、采样、阈值、用途、保留期、删除延迟与恢复后复删|先跑清理和撤销，再用合成事件验证拒收、限流、汇总和过期删除。获批后才小范围接收。现有 EVENTS 阈值无法证明不同人数，需要逐人删除或人数抑制时保持关闭|

## 第三批　模型效果与企业可靠性

[实施清单](../../design/enterprise-reliability/IMPLEMENTATION_SLICES.md#L73)将 ER-S22～S25 记为 TODO。沿用[前置依赖](../../design/enterprise-reliability/PLAN.md#L83)和[验收 V21～V24](../../design/enterprise-reliability/VALIDATION_PLAN.md#L35)，后续单独排期。

|切片|建议合并推进的事项|完成依据|
|---|---|---|
|S22|A6 转化时序、点击时可见的特征、样本成熟度和按时间切分|可复跑固定样本，拒绝点击前转化、未来数据泄漏、未成熟负例|
|S23|训练质量、制品可追溯和在线模型装载|空验证集、NaN、无最佳模型停止导出。训练数据、特征、代码、ONNX 与实际在线打分版本可核对|
|S24|`v1` 与 `onnx` 有效点击实验、分母、去重、窗口、水位、回退模型占比和原始值/CUPED 重算|样本或版本证据不足时拒绝给收益结论。A5 继续验证多转化归因稳定性，R7 验证特征就绪后的候选区分度|
|S25|新旧版本共存、在途交易、消息恢复、数据与配置恢复、切换回退|实测恢复时间和恢复点，对账无重复收费和遗留义务。PG 演练可提供一部分证据，仍需全链路联合演练|

本机 `ad-serving` 启动日志记录 `model_dfm_cvr.onnx` 与 `model_uplift.onnx` 加载失败并进入回退路径。主库 `ad_conversion_fact`、`ad_uplift_assignment` 盘点时均为 0 行。先区分可选模型未提供和预期模型装载失败，核对功能开关以及实际服务版本。A7 另需获批的随机双组数据、成熟窗口和离线评价。合成数据不能作为真实收益证据，不为消除日志而开启采集或增量竞价。
