# 控制台后端联调改造方案

2026-12-29 · 基线 [cc304c70](https://github.com/lirji/recsys/commit/cc304c70ba8a7dc9f83864d88ef11e024d32a940) · [B1–B5 实施状态与环境准入](BACKEND_RESULT.md)

[详细设计](BACKEND_DESIGN.md) · [接口联调清单](INTERFACES.md) · [OpenAPI 3.1 草案](PROPOSED.openapi.yaml) · [前端验收记录](RESULT.md#第二阶段全前端升级)

## 范围和完成条件

第一步先验证谁能读写哪一个对象。随后用真实服务接通只读查询，确认数据与权限后再开放命令。体验数据有独立的审批和停收流程。本页保留原始计划。实际文件、开关、迁移和验证范围以[实施结果](BACKEND_RESULT.md)为准。

|范围|基线可复用|本轮设计目标|
|---|---|---|
|接口与前端|W1–W9 已合入，17 项有契约和浏览器隔离场景|逐项实现 14 GET、3 POST，证明真实来源、拒绝路径和数据归属。设计基线为 0/17|
|身份与数据|网关校验终端身份，内部令牌传递主体和角色，广告服务已有授权客户端|收窄新增敏感路由。每次按主体、范围、资源、动作授权，覆盖直连、撤权和审计|
|目录|14 种写、两种命令查询、双分片可靠协议已存在|未就绪或错误路由必须在业务写前拒绝。两条旧查询、14 种旧写不重复计入 17 项|
|实验与报表|配置现值、Redis 单项覆盖、A/B 报表及可选 CUPED|版本原子提交，按报表实际统计窗口保存不可变配置片段，保留无法证明的时间空档|
|环境与数据治理|OIDC、Grafana 外链、指标和链路配置已有基础|分别取得真实 Casdoor、授权平台、Grafana、Tempo、指标、日志、生产采样证据。采集须有批准记录及保留、删除机制|

不新增页面、导航、公共管理口或通用工作流服务。保留默认构建、既有报表和原有业务路径。沿用 I7 的构建与回归检查。平台容量、SLO、数据保留时长、生产权限和发布时间由相应负责人确认。未确认的能力独立关闭。

## 服务分工和取舍

|决策|考虑过的方案|建议及代价|
|---|---|---|
|服务边界|单独新建运维服务、网关聚合、现有服务各自承担|网关只认证和路由。`recsys-console` 负责观测、事件和体验，广告服务持有目录，推荐引擎持有实验，离线作业发布报表。增加跨模块契约检查，避免引入新的部署单元|
|授权|只按 ADMIN、每个服务自建名单、复用授权平台|复用现有 SDK 并为敏感资源补模型。单组织部署先行，依赖中断时拒绝且可识别。新增资源模型须和权限平台共同验收|
|查询|浏览器直接查询下游、服务端固定查询|固定目标、查询模板和输出白名单。服务端承担时间窗、截断、脱敏和并发限制，真实来源不满足时明确返回缺测或错误|
|并发操作|逐项写后补偿、统一异步平台、领域内事务|事件和实验采用各自 PostgreSQL 本地事务及持久回执。目录沿用 C16 的步骤、Outbox 和恢复机制。不同服务之间不引入分布式事务|
|分页|全量拉取后筛选、跨请求保持数据库事务、限时快照|授权后按有界批次查询，短期保存快照引用，翻页复核权限。付出有限的快照存储，超限明确失败，禁止回退全量|
|实验|按文件日期推断、实时拼接现值、发布不可变历史|按作业窗口冻结已证明区间。使用 PostgreSQL 版本和只读投影，需要治理旧写及多实例切换，证据不全时有空档|
|体验|保存原始浏览器明细、仅存批准维度的分桶计数|采用后者。数据量和暴露面更小，无法据此声明独立人数或精确去重。人数门槛另见 [I3](BACKEND_DESIGN.md#i3-体验采集和保留)|

**部署假设。** 首期沿用单组织和现有 PostgreSQL、Redis、授权平台。引擎、离线和控制台的默认数据源指向同一业务库，目标环境必须核对物理库、schema 和最小权限。跨模块只通过显式版本化只读投影交换数据。若分库或无法隔离数据库权限，暂停报表绑定，改用经评审的导出与导入契约。广告两分片保持独立。所有容量建议先在隔离环境测量。

## 接口与验收索引

方法和路径见[逐端点输入输出](INTERFACES.md#按端点查缺口)。下表按实际接入顺序列出全部 `operationId`。同一行的验收编号贯穿真实调用、服务断言和回退复测。字段、必填项和限制由原 OpenAPI 与清单维护。

|阶段|编号|操作|服务|构建键|必须取得的证据|
|---|---|---|---|---|---|
|B2|I1-01|GET `readTrace`|console|`traces`|已采样调用与原请求对应，另一个主体不可见，超限截断且无私密字段|
|B2|I2-01|GET `readMetricHistory`|console|`series`|时间格与发布点对齐，缺测断线，零流量和超预算可区分|
|B2|I4-01|GET `searchIncidents`|console|`incidents`|同源不同事件、并发更新、筛选和游标过期均可区分|
|B2|I4-02|GET `readIncident`|console|`incidents`|详情与列表同一对象，候选人和可用动作按当前权限投影|
|B2|I4-03|GET `readIncidentLogs`|console|`incidents`|独立日志授权，按事件和时间裁剪，追踪号过滤准确|
|B2|I4-05|GET `readIncidentCommand`|console|`incidents`|用预置回执验证原号和对象绑定，B4 再测真实丢响应|
|B3|I5-01|GET `readCatalogCapabilities`|advertiser|`catalog-writes`|两个分片和路由均安全才允许声明可写，B3 只验证关闭和拒绝|
|B3|I5-02|GET `searchAdvertisers`|advertiser|`catalog-pages`|授权集合内跨分片升序，长 ID 精确，无重复漏项|
|B3|I5-03|GET `searchAds`|advertiser|`catalog-pages`|广告归属、审核筛选、嵌套 ID 和撤权失效正确|
|B3|I6-01|GET `readReportContext`|console|`experiment-history`|文件、运行号、统计窗、版本切换及空档可追溯|
|B3|I6-02|GET `readCurrentExperiment`|rec-engine|`experiment-versions`|版本与快照同一次读取，命令关闭时动作集为空|
|B3|I6-03|GET `readExperimentVersion`|rec-engine|`experiment-versions`|旧版本在修改和回滚后逐字段不变|
|B3|I6-05|GET `readExperimentCommand`|rec-engine|`experiment-versions`|预置回执仅原主体可查，B4 验证真实终态|
|B4|I4-04|POST `submitIncidentAction`|console|`incident-actions`|并发认领仅一人成功，移交、恢复、失权和审计一致|
|B4|I6-04|POST `submitExperimentCommand`|rec-engine|`experiment-commands`|应用、清除和回滚均生成新版本，冲突零部分写入|
|B5|I3-01|POST `sendExperienceBatch`|console|`experience-send`|批准范围内才接收，整批拒绝多余字段，撤销后立即停收|
|B5|I3-02|GET `readExperienceSummary`|console|`experience-read`|合成样本与计数一致，低于阈值不可见，过期删除可核验|

B2 共 6 GET，B3 共 7 GET，B4 共 2 POST，B5 共 1 GET 和 1 POST。B1 与 14 种目录写入的专项验收独立计数。`catalog-writes` 同时控制预检和发起提交，**B3 直接测接口，不在共享前端打开这个键**。

## 页面和调用关系

沿用[第二阶段组件与路由](PLAN.md#执行顺序路由与组件树)及[构建开关](../../../console/src/config/features.ts)。以下为联调入口，界面结构保持原样。

|入口与组件|调用关系|不可用时的用户结果|
|---|---|---|
|`/observability` → Observability → TraceTimeline、ServiceHistory、Experience|从一次响应打开调用树，按服务窗口查看序列。体验本地采集、聚合、传输分别控制|保留当前指标与本标签记录。未采样、无数据、错误分别呈现，停收不影响业务登录|
|`/alerts` → Alerts → IncidentList，与 `/diagnosis` 往返|从信号查事件，读详情、日志，再确认动作和回查|快照仍可读。无日志权限不发请求，冲突重读，未知结果保留原号|
|`/advertiser` → AdvertiserList → AdList → AdDetail|选择已授权广告主和广告，写前独立预检，按开户或广告主作用域回查|分页失败保留筛选，准入失败保留草稿，未决时阻止同一作用域新写|
|`/reports/:category` ↔ `/bucket-board`，`/experiment` → ExperimentConsole|以文件读取历史版本，在管理页比较并按版本提交|报表无绑定时仍可看原表。版本模式隐藏旧逐项写，冲突保留草稿，回滚也要重新确认|

所有新读取都核对当前身份。退出、换组织、权限撤销后清空受限结果，迟到响应不能进入新身份的缓存。前端撤销请求不能撤销已提交命令。未决编号仅保存在标签页内存中，离开前须留存编号。

## 分阶段实施计划

实施从 B1 开始。下列步骤按依赖排列，交付一项即按上表留证。B2、B3 可在 B1 过关后分别验证，B4 逐域依赖对应读取和回查，B5 的审批可提前准备。单个来源不可用时保留该项关闭，其他独立项继续。

### B1 先收窄访问范围

1. 先固化现有公开读取与身份回归。检查 [GatewaySecurityConfig](../../../recsys-gateway/src/main/java/com/recsys/gateway/security/GatewaySecurityConfig.java)、[IdentityPropagationFilter](../../../recsys-gateway/src/main/java/com/recsys/gateway/security/IdentityPropagationFilter.java)、[InternalSecurityConfig](../../../recsys-platform/src/main/java/com/recsys/platform/security/InternalSecurityConfig.java)、[控制台放行配置](../../../recsys-console/src/main/resources/application.yml) 和 Nacos 覆盖。以兼容清单取代控制台整段放行，其他服务链路保持原行为。
2. 在 `recsys-console`、`recsys-rec-engine` 的 `pom.xml` 及各自 `security/` 包接入已有授权 SDK。扩展广告服务 `authz/AdvertiserAuthz.java` 的严格判权入口。先核对外部授权模型、可信主体、组织隔离和测试关系，再接入真实资源。新增统一错误走 `contracts/errors.json` 及现有生成流程。
3. 在 `GatewaySecurityConfigTest`、`IdentityPropagationFilterTest`、`ServletSecuritySmokeTest` 附近增加矩阵测试。只在测试上下文装配占位处理器验证路径，禁止上线返回成功的空实现。逐服务验收 [A01–A06](BACKEND_DESIGN.md#授权验收矩阵)，先证明不应到达的调用次数为零，再开放对应读取。

### B2 接通观测与事件读取

1. `recsys-console` 增加 `trace/TraceController.java`、`trace/TraceQueryService.java` 和受限下游客户端。核实追踪归属数据，再以真实采样请求核对时间线、裁剪和缺失。Grafana 外链单独验收。
2. 在 `system/SystemController.java` 增加序列读取，拆出 `MetricSeriesService.java` 和历史查询配置，保留 `SystemMetricsService.java` 即时查询。依次验证指标源、发布记录、SLO 分母。
3. 在 `incident/` 增加信号接收、列表、详情、日志和回执查询。复用 `diagnosis/DiagnosisService.java` 的来源定义，保留 `alerts/AlertsService.java` 的只读行为。先建命令表再开放回查。真实日志授权未就绪时 `canReadLogs=false`。
4. 验收 I1-01、I2-01、I4-01 至 I4-03 和 I4-05。对照一次从调试到调用树、告警到事件和日志的完整访问，验证切换主体后页面、缓存和服务端均不再返回原数据。

### B3 准备目录和实验读取

1. **先装拒绝逻辑。** 网关与 `recsys-advertiser` 的 `catalog/` 增加命令头检查及能力声明，接入 `CatalogRuntimeBinding`。在 `AdvertiserController`、`AdController` 新增固定搜索映射，补 `CatalogSearchService`、`CatalogSearchMapper` 与 XML。验证旧版路径误匹配、主体过滤、两分片分页和关闭写入时原号仍可查。
2. **再准备版本权威。** `recsys-rec-engine/experiment` 增加版本仓储、只读控制器、配置加载和生效证明。联动 `ExperimentService`、`ExperimentOverrideService`、`RecommendOrchestrator`、`RecCache` 以及广告和混排分桶调用点。隔离库演练导入、旧写冻结、版本读取、节点切换与空档，不提前开放版本命令。
3. **最后绑定报表。** `recsys-offline` 改 `AbReportJob`、`PublishReportsJob` 及对应 Mapper XML。`recsys-console/report` 增加绑定查询，投影只读，旧 CSV 路径保留。先发布引擎只读投影，再发布离线产物，最后启用历史读取。
4. 验收 I5-01 至 I5-03、I6-01 至 I6-03、I6-05。只有真实文件和版本可互相核对，才允许放开历史入口。旧写仍开放时只做影子比对，不宣称版本权威已切换。

### B4 分别开放命令

1. 在 `incident/IncidentActionService.java` 落实条件迁移、时间线和持久回执。真实丢响应后复验 I4-04、I4-05。失败时关闭新动作，保留详情与回查。
2. 在 `experiment/ExperimentCommandService.java` 落实原子应用、清除和回滚，`ExperimentAdminController.java` 阻断旧写旁路。复验 I6-04、I6-05、配置传播、缓存隔离及之后生成的跨版本报表。
3. 在 `CatalogWriteRouter`、`CatalogCommandRepository` 和广告主、广告、创意、竞价词四个控制器统一检查命令作用域和载荷。按[目录运行手册](../../design/enterprise-reliability/CATALOG_EVENTS_RUNBOOK.md)核对双库、写实例与投影。逐项跑 [D01–D14](BACKEND_DESIGN.md#目录写入矩阵)，含开户、跨库、滚动部署、拒绝、停库、丢响应和原号核对。通过后才允许预检返回三项真值。
4. 三类写入口独立启用。每类先在隔离环境验证首次提交、相同意图重放、同号异参、撤权、并发和结果未知。每次只放开一个域，回查通路先于写入且晚于写入关闭。

### B5 审批后接入体验数据

1. 数据负责人和前端平台先确认[采集政策](BACKEND_DESIGN.md#i3-体验采集和保留)。`recsys-console/experience` 增加接收、聚合、保留清理和停收策略。网关限制体积和速率。审批缺失仅使用隔离的合成数据。
2. 先验证拒收和删除，再用合成样本验证聚合查询。对照 `console/src/api/nav.ts`、`experience.ts` 和 `experienceSummary.ts` 核查模板、枚举、去标识与拒绝行为。完成 I3-01、I3-02 后，只有获准的构建和环境可试点。
3. 先演练接收端停收，再演练采样归零并重建前端。确认后台清理独立运行。生产采样另需授权和真实环境记录。

### 各阶段共同交付物

上述包名相对于各模块 `src/main/java/com/recsys/<模块包>/`。持久化改动同时覆盖 `persistence/mapper/primary/`、`src/main/resources/mapper/<模块包>/primary/`、`db/<业务目录>/` 与对应 `src/test/`，包名分别为 `console`、`advertiser`、`recengine`、`offline`。新增文件名为建议落点，保持当前 Mapper 扫描与主源事务边界。每个阶段提交时同步具体接口、开关、迁移和对应验收结果。实际状态以带提交和环境的验收记录为准。

## 验证和启停

在仓库根目录按变更范围运行下列检查，保留[全仓 CI](../../../.github/workflows/ci.yml)及[前端检查](../../../.github/workflows/console-ci.yml)已有专项。以下是本地复验入口。

```sh
uv run --script console/scripts/check-proposals.py
python3 scripts/test_persistence_boundaries.py
python3 scripts/check_persistence_boundaries.py
python3 scripts/test_error_codes.py
python3 scripts/generate_error_codes.py --check
python3 scripts/check_public_errors.py
mvn -B -e -pl recsys-gateway,recsys-console,recsys-advertiser,recsys-rec-engine,recsys-offline -am test
mvn -B -e clean verify
```

- **契约与浏览器。** 在 `console/` 按 [README](../../../console/README.md) 运行干净安装、令牌、lint、类型、单测、构建、默认和扩展浏览器、性能检查。保留隔离拦截用例。另用独占端口构建仅含当批键的前端，经真实网关运行，禁止拦截待验路径。核对请求次数、主体切换、超时后的回查与零补写。
- **真实依赖。** 用独占 PostgreSQL、Redis、实际分片规则和目录所需 Kafka，分别在条件更新前、提交后返回前、消费确认前注入故障。核对最终行、命令、审计和副作用次数。接口调用成功不能替代这些断言。
- **证据格式。** 每项记录用例号、提交、环境与时间、构建键、有效服务配置、测试主体类别、脱敏对象和命令号、请求结果、数据库及下游断言、撤回结果。分开标注模拟、真实服务、真实下游、生产。留空项记为未验证，禁止复制令牌、敏感日志和真实体验明细。
- **失败与撤回。** 越权、敏感字段外泄、重复业务效果、可绕过旧写、错误报表归属或停收失效，任一出现即停相关能力并保全证据。先服务端拒绝新意图，保留已受理命令的回查和恢复，再移除对应前端键重建。未决全部核对后才考虑撤下读取。数据迁移、反向切换及已提交业务效果按[分域恢复方案](BACKEND_DESIGN.md#发布与故障恢复)处理。

## 待确认事项

|负责人|待确认内容|未确认时的边界|
|---|---|---|
|身份与权限平台|首期组织、可信签发方、授权资源模型、主体映射、试点账号及撤权传播时限|只用隔离主体，不放开受限数据|
|观测与值班团队|追踪资源归属、采样和留存、指标定义、发布记录、SLO、事件来源、移交规则、日志授权及脱敏|按缺失来源关闭相应入口，不推断健康或恢复|
|广告服务负责人|严格模式切换窗口、旧客户端清点、分片登记和未决命令恢复责任|保留当前部署策略，禁止新可靠入口发送命令|
|实验与离线负责人|静态配置权威、服务实例清单、实际生效判据、报表时区和统计窗、分库与投影权限|只读核对，证据不足不生成版本绑定|
|数据与安全负责人|体验采样、最小聚合口径、删除和备份期限，命令、审计、快照的保留期限|禁止真实体验传输，不承诺未批准的恢复期限|
|环境负责人|隔离地址、Casdoor 租户、Grafana 与 Tempo 数据源、真实测试记录和发布范围|生产验收保留未验证，不随代码合入自动启用|
