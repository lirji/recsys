# 前端升级接口清单与联调约定

**后端设计入口**　[改造方案与分阶段验收](BACKEND_PLAN.md) · [详细设计与故障恢复](BACKEND_DESIGN.md)。两份文档以 `cc304c70` 为基线，沿用本清单的操作编号与契约，实际落点和剩余环境工作见 [B1–B5 实施结果](BACKEND_RESULT.md)。

2026-12-29 · 对照 12cd4f01，关联 [实施计划](PLAN.md#第二阶段全前端实施) 和 [核查结果](AUDIT.md)。接口前缀均为同源路径。下表的“缺”指基线时缺少的服务端能力。其路径、字段、上限、错误和权限是供前后端评审的 **v1 建议契约**，不构成现网承诺。隔离构建用 Playwright 截获请求，默认构建不会调用这些路径。

## 按交付方查缺口

基线缺少的 **17 个 HTTP 操作** 已实现，分别为 14 个 GET 和 3 个 POST。建议将 [OpenAPI 3.1 草案](PROPOSED.openapi.yaml) 导入接口工具，按 operationId 分配联调任务。前端有对应入口和隔离场景。真实服务的路由、数据、资源授权和审计尚未验收。服务端还有几项不增加 URL 的要求，尤其是 I5 中 14 种目录写入必须在准入不足时拒绝命令头，I6 需要保存报表运行期的不可变快照。

|编号|服务端责任边界|已有，可直接核对|缺少，按依赖顺序列出|前端启用项|
|---|---|---|---|---|
|I1|网关、recsys-console、追踪存储|响应 traceId、requestId，选配 Grafana Explore|指定请求的授权、脱敏调用树|traces|
|I2|recsys-console、Prometheus、发布记录、服务负责人|GET /api/console/system/health、/system/metrics 的实时值|历史序列、发布点、统计窗口、目标与有效分母|series|
|I3|前端平台、网关、recsys-console|当前标签页 GET 与渲染统计|体验批次接收、聚合读取，采样策略与保留期审批|vitals、experience-read、experience-send 各自独立|
|I4|recsys-console、事件存储、日志服务、值班权限|GET /api/console/alerts、/diagnosis 的当前信号|事件列表与详情、脱敏日志、允许动作、带版本写和回查|incidents、incident-actions|
|I5|recsys-advertiser|目录 CRUD、两种命令 GET、两套游标、作用域权限|可靠准入能力声明、严格拒绝错误路由、两种授权列表游标分页|catalog-commands、catalog-writes、catalog-pages|
|I6|离线作业、报表索引、实验服务|原始及可选 CUPED 列、GET /api/experiment、逐项改权重|文件与生效版本映射、版本化读取、条件原子提交、回滚和命令核对|experiment-history、experiment-versions、experiment-commands|
|I7|前端工程|Vite 资产、Chromium、TypeScript 跟踪与 CI|无业务新接口。线上统计复用 I3|默认执行|

开关以 `VITE_CONSOLE_FEATURES` 中逗号分隔的完整键匹配。未配置、空、未知均不启用对应功能，没有“全部启用”通配符。读取和写入独立，写入依赖相应读取能力。传输另需合法的 `VITE_EXPERIENCE_SAMPLE_RATE` 和 `VITE_CONSOLE_BUILD`。不能把开关当成用户权限。真实启用前分别核实下列服务端约束。

## 按端点查缺口

本表仅列拟议端点。路径参数在花括号内。输入格列出查询参数或 POST 请求体类型，响应格对应草案中同名 schema。是否必填、限额和枚举以草案及下文为准。I4、I5、I6 提交类开关还须开启相应的读取开关。

|编号|用途|方法与路径|查询或正文|成功响应|开关|
|---|---|---|---|---|---|
|I1|读取脱敏调用树|`GET /api/console/traces/{traceId}`|无|`Trace`|`traces`|
|I2|读取历史指标、发布点和目标|`GET /api/console/system/series`|service、metric、fromMs、toMs|`Series`|`series`|
|I3|接收限量体验分桶|`POST /api/console/experience/batches`|`Batch`|200 或 204|`experience-send`|
|I3|读取按构建和模板分组的体验计数|`GET /api/console/experience/summary`|window|`Summary`|`experience-read`|
|I4|按时间和来源查事件|`GET /api/console/incidents`|source、state、fromMs、toMs、cursor、limit|`IncidentPage`|`incidents`|
|I4|读取事件、可用操作和处置时间线|`GET /api/console/incidents/{id}`|无|`IncidentDetail`|`incidents`|
|I4|按时间窗及可选追踪号读取脱敏日志|`GET /api/console/incidents/{id}/logs`|fromMs、toMs、traceId|`LogPage`|`incidents`|
|I4|有条件地认领、移交或恢复|`POST /api/console/incidents/{id}/actions`|`IncidentAction`|`IncidentReceipt`|`incident-actions`|
|I4|用原编号核对事件处置|`GET /api/console/incidents/{id}/actions/{commandId}`|无|`IncidentReceipt`|`incidents`|
|I5|核对目录可靠写入准入|`GET /api/advertiser/catalog-capabilities`|无|`Capabilities`|`catalog-writes`|
|I5|在授权集合内分页搜索广告主|`GET /api/advertiser/search`|q、status、cursor、limit|`AdvertiserPage`|`catalog-pages`|
|I5|在广告主范围内分页搜索广告|`GET /api/advertiser/{advertiserId}/ad/search`|q、status、review、cursor、limit|`AdPage`|`catalog-pages`|
|I6|按文件查真实生效的版本片段|`GET /api/console/report/experiment-context`|name|`ReportContext`|`experiment-history`|
|I6|读取当前实验版本和可用操作|`GET /api/experiment/versions`|无|`Versions`|`experiment-versions`|
|I6|读取单个不可变版本|`GET /api/experiment/versions/{version}`|无|`Version`|`experiment-versions`|
|I6|按版本原子应用、清除覆盖或回滚|`POST /api/experiment/commands`|`ExperimentCommand`|`Receipt`|`experiment-commands`|
|I6|核对实验命令原号|`GET /api/experiment/commands/{commandId}`|无|`Receipt`|`experiment-versions`|

现有目录的两条命令回查 GET 和原业务写入未计入 17 个缺口。I3 的本地采样与 I7 的构建检查可独立运行。I1–I4 和 I6 的敏感查询必须先建立明确的权限边界。

### 从接口定位到前后端代码

下表按当前仓库的职责列出核对入口。现有控制器只用于确认相邻能力和权限边界。新增能力要在对应服务实现，入口文件的选择仍可由维护者调整。

|分组|前端调用和解析|服务端核对入口|
|---|---|---|
|全部|[构建开关](../../../console/src/config/features.ts)、[按身份读取](../../../console/src/api/scoped.ts)|[网关访问规则](../../../recsys-gateway/src/main/java/com/recsys/gateway/security/GatewaySecurityConfig.java) 和 [控制台的公开前缀](../../../recsys-console/src/main/resources/application.yml) 须分别核对，尤其注意新增的敏感读取|
|I1、I2|[调用树](../../../console/src/api/traces.ts)、[历史指标](../../../console/src/api/series.ts)|[系统控制器](../../../recsys-console/src/main/java/com/recsys/console/system/SystemController.java) 提供当前系统数据。新增的调用树和聚合序列要分别约束授权范围、来源和时间窗|
|I3|[限量发送](../../../console/src/api/experience.ts)、[分桶汇总](../../../console/src/api/experienceSummary.ts)|[控制台服务](../../../recsys-console/src/main/java/com/recsys/console) 缺接收与汇总。先确定可收字段、保留与删除策略，再分别验收授权和停收|
|I4|[事件和日志](../../../console/src/api/incidents.ts)、[动作与回查](../../../console/src/api/versionCommands.ts)|[当前告警](../../../recsys-console/src/main/java/com/recsys/console/alerts/AlertsController.java) 与 [诊断](../../../recsys-console/src/main/java/com/recsys/console/diagnosis/DiagnosisController.java) 只提供当前信号。事件还需要持久标识、动作版本和审计|
|I5|[授权分页](../../../console/src/api/catalogPages.ts)、[准入与写入](../../../console/src/api/catalogWrites.ts)、[已存在的命令查询](../../../console/src/api/catalogCommands.ts)|核对 [广告主](../../../recsys-advertiser/src/main/java/com/recsys/advertiser/AdvertiserController.java)、[广告](../../../recsys-advertiser/src/main/java/com/recsys/advertiser/AdController.java)、[写入路由](../../../recsys-advertiser/src/main/java/com/recsys/advertiser/catalog/CatalogWriteRouter.java) 和 [命令查询](../../../recsys-advertiser/src/main/java/com/recsys/advertiser/catalog/CatalogCommandController.java) 的独立启用条件|
|I6|[报表与历史版本](../../../console/src/api/experimentVersions.ts)、[条件提交和原号回查](../../../console/src/api/versionCommands.ts)|[报表控制器](../../../recsys-console/src/main/java/com/recsys/console/report/ReportController.java) 提供索引和文件，[实验管理](../../../recsys-rec-engine/src/main/java/com/recsys/recengine/experiment/ExperimentAdminController.java) 提供现值和逐项变更。文件关联与原子命令分属两个服务|

### 共用约定

- **授权是接入前提。** GatewaySecurityConfig 当前对 GET /api/console/** 放行，服务端也有公开前缀。I1–I4 与 I6 报表历史配置读取应在公开规则前独立匹配，按角色、范围和具体资源二次授权，禁止 nosec 运行这些能力。当前按单组织服务，内部透传不能证明任意租户归属。多租户前须由可信身份派生组织并在服务端查询中限定，不接受 URL 指定主体。角色撤销后禁止旧对象进入新缓存。
- **数据形状。** 时间点使用 UTC epoch 整数毫秒，durationUs 单独用微秒，比例使用 0–1，缺值为 null。业务 long ID 用正十进制字符串，版本为不可计算的稳定字符串。游标为有界不透明值，由服务端绑定主体、筛选、排序、时间窗及快照，调用方仅回送。未返回合法游标不提供下一页。GET 成功返回 200 JSON，禁止用 HTML 登录页回退。服务端给敏感读取配置 Cache-Control: no-store。
- **错误。** 400 参数错误，401 身份失效，403 未授权，404 当前范围未找到，409 版本/意图/游标冲突，429 限流，503 依赖不可用。错误体沿用项目已登记的 code、可选 traceId，新增错误码经 contracts/errors.json 与生成器同步。界面不展示远端异常原文。403/401 清空受限内容。无数据与查询失败分开，错误路由绝不自动降级为另一条写入路径。
- **写入。** 使用浏览器生成的一次性 UUID，服务端应绑定可信主体、资源、期望版本、动作及规范化载荷，重复相同意图返回原结果，不同内容 409。结果未知时只能按原号回查，未找到不能证明没执行。提交中禁重复，禁止自动补发。记录操作者、时间、对象、旧新版本和命令号，前端不提交审计身份。要求服务端公布幂等保留期，未确认前不承诺可恢复时长。

## I1 调用树

`GET /api/console/traces/{traceId}`。ADMIN，服务端验证该主体可查看此请求所涉及的资源与时间范围。只接受非全零 32 位十六进制标识。服务端负责固定下游、限窗、限并发、审计和裁剪，不开放 TraceQL、代理 URL 或任意存储查询。返回如下。

`{traceId, rootStartMs, durationUs, truncated, spans:[{spanId, parentId, service, operation, startOffsetUs, durationUs, status}]}`

spanId 为 16 位非全零十六进制，根 parentId 为 null。status 为 OK、ERROR 或 UNSET。最多 300 段，超限由后端截断并标记。service 为最多 120 字符的稳定标识。operation 为不超过 160 字符的操作名或模板，可前置方法和一个空格，如 `GET /api/items/{id}`。startOffsetUs 相对 rootStartMs，可为负，durationUs 不应为负。浏览器按返回总时长和段偏移共用刻度，不累加并行段。服务端须做模板化，禁返 SQL、请求体、凭据、用户 ID、原始标签及堆栈。404 统一提示“未查到”，不区分未采样或到期。联调采集一条已授权完整调用和一条其他主体不可见调用，核对父子、并行、截断和孤立段。需要配置真实采样和留存。

## I2 历史指标、发布与目标

`GET /api/console/system/series?service=...&metric=...&fromMs=...&toMs=...`。ADMIN。service 为 recommendation 或 ads，metric 为 qps、errorRate、p95、p99、saturation。固定 15 分钟、1 小时或 24 小时。返回如下。

`{service,metric,fromMs,toMs,stepSec,unit,coverage,source,points:[{atMs,value}],releases:[{atMs,version}],slo:null|{target,eligible,good,fromMs,toMs}}`

吞吐单位 qps、时延 ms、其余 ratio。服务端按固定聚合配置输出至多 360 个时间点，以 fromMs 为首个时间点，后续按整数步长 stepSec 对齐，时间点不得超过 toMs。含端点最多 361 个格子，返回点不超过 360 个，建议按窗口选用 15、60、300 秒。无样本显式给 null，缺失格子与同刻冲突值按缺测断线。coverage 取 0–1 或 null，最多 100 个发布点。服务端合并分布后求分位，不能平均多实例 P99。目标与指标窗口可不同，分别回显。实时接口仅提供当前页签内最近 40 个不同的检查时刻，读取失败记录本地时间并留断点。eligible 与 good 是同一有效口径的总量及达标量，good 不超过 eligible。消耗比例为 `(eligible-good)/(eligible*(1-target))`，零流量、目标为 100% 时不除零，目标缺失只显示指标。确认目标、例外、周期、最小覆盖后才用于运维考核。联调核对数据源、同一发布时间、缺测和预算超支。

## I3 浏览器体验

- `POST /api/console/experience/batches`，已授权的 ADMIN 试点。请求 `{events:[{build,routeTemplate,metric,valueBucket,resultClass,deviceClass,sampleRate}]}`，每批最多 20 条，200 或 204 即结束。只记有限的路由模板，版本须来自构建，设备 mobile 或 desktop。指标分为文档 LCP/INP/CLS、站内切换、首个业务读取、HTTP 往返与渲染错误。禁止 URL、路由实参、标识、时间线、DOM、请求载荷、令牌、异常原文或 PerformanceEntry。接收方按枚举与范围逐字段拒绝额外内容，以接收时间分桶，另有速率和大小限制。
- `GET /api/console/experience/summary?window=...`，ADMIN，窗口 15m、1h、24h。返回 `{fromMs,toMs,rows:[{build,routeTemplate,metric,valueBucket,resultClass,deviceClass,count}]}`，每行是桶内计数，最多 500 行。仅统计合法样本，缺值不能解释为 0。应另行确认保留期、最小聚合人数、授权、抽样比例及停用流程，默认无发送。
- **枚举与统计口径。** routeTemplate 仅可取 api/nav.ts 的导航常量或五个详情模板 `/advertiser/ad/:adId`、`/advertiser/:id`、`/advertiser/:id/report`、`/advertiser/:advId/ads`、`/reports/:category`。排除登录、回调、未知页及观测页。build 由 1–48 位字母、数字、下划线、点和短横线构成，须以字母或数字起始。sampleRate 大于 0 且不超过 1，按会话抽样。deviceClass 用采样时的视口分组，低于 768 为 mobile。count 为正安全整数，完整维度组合不重复，toMs 与 fromMs 的差值必须恰好等于请求窗。
- metric 分为 `http`、`firstRead`、`navigation`、`LCP`、`INP`、`CLS` 和 `renderError`。前两个分别为白名单 GET 的往返和当前路由首条完成的白名单读取，自发起页归类。resultClass 取 ok、client（4xx）、server（5xx）或 network（无响应）。navigation 从路径变化提交至懒加载页面挂载，排除初始文档。三个文档指标以首次加载模板为准，未加载库、切换身份或观察结束不补采。以上非请求耗时的正常样本 resultClass 为 ok，渲染异常仅取 render。指标条数不等于用户量。
- valueBucket 的毫秒区间按左闭右开分为 lt100、lt500、lt1000、lt2500、lt4000、ge4000。CLS 取 clsLow（低于 0.1）、clsMid（0.1 至低于 0.25）、clsHigh（至少 0.25），渲染异常只取 error。这些分界用于分桶，暂不定义达标线。单标签保留最近 200 条，发送仅取本轮最后 20 条，下一次可见后只收新样本。
- 客户端不依赖上报结果，不经业务续期重发、不跟随重定向、禁带 referrer、禁持久化。隐藏/离开时最多尝试一次，断网、限流或认证失败丢弃，401/403 停止本会话的采集传输，暂停、清除与身份变化取消排队及在途。联调需检查原始收包，故障不能导致业务退出或重复写入。

## I4 事件、日志和动作

所有路径以 `/api/console/incidents` 为根。ADMIN 加事件权限。当前 alerts 返回的 {level,source,message,ts} 不能作为事件号。

|方法及后缀|输入|成功响应|
|---|---|---|
|GET 根|可选 source、state、fromMs、toMs、cursor，limit=20|`{items:[{incidentId,source,severity,openedAt,lastSeenAt,state,version,assigneeLabel}],nextCursor}`|
|GET /{id}|事件号|上行单项加 `{summary,allowedActions,assignees:[{id,label}],canReadLogs,timeline:[{atMs,action,actorLabel}]}`|
|GET /{id}/logs|fromMs、toMs，至多 24h，可选完整 traceId|`{incidentId,items:[{atMs,service,level,summary,traceId}],truncated}`。最多 100 项，服务端预先做字段白名单与脱敏|
|POST /{id}/actions|`{commandId,expectedVersion,action,assigneeId?}`，仅移交带目标|`{incidentId,commandId,state,version}`|
|GET /{id}/actions/{commandId}|原事件及命令|与动作响应一致|

事件号、版本、移交 ID 和服务名按稳定标识校验，以字母或数字开头，后续可有点、短横线、冒号与下划线，最长 120 字符。openedAt 和 source 在事件存续期内不可变。按 lastSeenAt 倒序、同值按 incidentId 固定排序。fromMs 与 toMs 须同时出现，起止有序、至多 24 小时。列表取 [openedAt, lastSeenAt] 与查询窗相交的事件。atMs 仅供前端标记定位，不作为 ID 或后端查询条件。游标不进入地址栏。assigneeLabel 未分配为 null。详情 summary 最长 1000 字符，assignees 最多 100 项，timeline 按时间最多 200 项，创建动作 OPEN，创建者允许“系统”，已恢复时 allowedActions 为空。日志 level 与 severity 同枚举，summary 最长 600 字符，traceId 可为 null，指定 traceId 时返回的所有记录必须匹配。日志的标签、正文、时间线及显示名一律由服务端脱敏，拒绝控制字符和额外私密上下文。

source 沿用 service、latency、data-quality，severity 为 ERROR/WARN/INFO。事件状态 OPEN、ACKNOWLEDGED、RESOLVED。动作 CLAIM、TRANSFER、RESOLVE 以服务端 allowedActions 为准。命令状态 PENDING、COMPLETED、REJECTED。接收并不代表完成。前端确认后先重读事件并比对授权、目标与版本，写入仍必须由服务端做原子条件判断。COMPLETED 须回显新版本。并发认领只有一人成功，409 回读新版本和处理人。失权不读日志，不将告警文案传入 URL。联调另查同源多事件、复发去重、跨主体日志拒绝、丢失响应及审计一致性。

## I5 广告目录

**已实现，需环境启用。** CatalogCommandController 与 CatalogWriteRouter 需要后端可靠模式。`GET /api/advertiser/catalog-commands/{commandId}` 用于当前主体开户，`GET /api/advertiser/{advertiserId}/catalog-commands/{commandId}` 用于归属范围，分别要求平台 administrate 且原 actor、一致 owner 且有 view。可传 afterStep、afterEvent 与 limit（1–100）。响应 `{commandId,advertiserId,state,phase,hasResult,errorType,summary:{steps:{items,nextCursor},events:{items,nextCursor},targets}}`。steps 含 shardId、stepKey、stepId、state、round、attempts、errorType。events 含 shardId、outboxId、aggregateVersion、state、round、attempts、brokerPartition、brokerOffset、errorType。targets 含 total、completed、conflicts、cancelled、paused、pending。两库两类独立游标，满页后可返回空页。超出安全整数范围的 long 建议补 Text 字段，当前显示未知。开户始终按原命令查，不能改走 owner。

**新旧路由混用时的 400。** 在 e5d3dacc 的广告控制器与 [统一异常处理](../../../recsys-platform/src/main/java/com/recsys/platform/web/GlobalExceptionHandler.java) 上用 Spring MockMvc 单独核对路由。业务服务用测试替身，不经过网关。旧版 `GET /api/advertiser/search` 和 `GET /api/advertiser/catalog-capabilities` 都命中 `GET /api/advertiser/{id}`，在转换 long 型 id 时返回 400、`VALIDATION_FAILED`，业务服务调用次数为零。对照组的数字详情与 `/permissions` 返回 200。此结果只说明旧控制器的路径匹配，实际网关和授权可能先行拒绝请求。

联调时分别核实两个固定路径和响应形状，不能单凭返回值不是 404、分页可用或权限查询成功就开启写入。新增映射后须复验数字详情、权限与两条命令查询。混合版本下旧节点仍可能将固定路径当作 id。分页失败不得退回全量查询，准入失败须保留表单且不发送业务写请求。参见 [旧路由和部分上线的浏览器用例](../../../console/e2e-extensions/catalog.spec.ts)。

**缺可靠写能力声明。** 建议 `GET /api/advertiser/catalog-capabilities`，返回 `{reliable:true,admission:true,strictHeaders:true}`，服务端与网关保证未启用或滚动切换时拒绝命令头写，不能回退旧模式忽略。每次提交先校验。现有 14 个 CRUD 方法不改原 URL、正文或参数，均传 X-Catalog-Command-Id，非开户再传 X-Catalog-Advertiser-Id，响应校验命令头。只读查询不依赖准入。单开 catalog-commands 时保留回查并停用目录写入口。两项同时关闭时沿用原始 CRUD。删除回执现有 ok 和数值 ID，建议另补相应 ID 的 Text 精确字段。未决编号只留当前文档内存，离开前需复制以便后续回查。必须完成可靠分片迁移、初始化、源与 writer 绑定、授权验证，才可独立开启写入。核对同号重放、同号异参 409、停库、撤权、删除后、已完成但事件暂停。

**缺授权分页。** 建议 `GET /api/advertiser/search` 和 `GET /api/advertiser/{advertiserId}/ad/search`，参数 q、status、review（仅广告）、cursor、limit=10。结果 `{items,nextCursor}`，沿用 AdvertiserWire 或 AdWire，长 ID 的 Text 字段必须精确。服务端先限授权集合再按 ID 升序筛选分页；q 匹配完整 ID 或名称片段。筛选变化游标作废。每页严格按 ID 递增，游标长度不超过 512。无总数不展示总页数。游标失效主动回首批，删除末条回前批，不能自动换成全量查询。

## I6 报表和实验版本

**已有。** `GET /api/console/report/index`、`GET /api/console/report/file?name=...` 继续读取原 CSV。AbReportJob 可选列遵循 [E6 设计](EXTENSIONS.md)，另含 insufficient_variance。原 GET /api/experiment 是合并后的当前值，可能有实例缓存。原逐项权重 POST、开关 POST、DELETE override 不提供版本条件或原子性。

**缺报表绑定。** 建议 `GET /api/console/report/experiment-context?name=...`，仅 ADMIN 且限当前能查看的报表和实验，不能仅凭报表权限读取配置。返回 `{fileName,runId,fromMs,toMs,segments:[{version,fromMs,toMs,snapshot}]}`。snapshot 沿用 ExperimentSnapshot。按真实生效时间给出片段，空数组表示无绑定，禁止以文件日期或当前权重补齐。单次最多 100 段，按左闭右开 UTC 时间范围返回，不得重叠或超出运行窗口。历史只读，不提供从报表直接回写。跨版本、空档、错文件、长区间与授权变化需验证。

**缺版本写。** experiment-versions 开启版本阅读和原命令查询，开启后不再出现原逐项写。experiment-commands 另行允许提交，单独开启无效。ADMIN，均以 `/api/experiment` 为前缀。GET /versions 返回 `{version,snapshot,allowedActions,versions:[{version,effectiveAt}]}`，GET /versions/{version} 返回 `{version,snapshot}`。snapshot 含 staticEnabled、enabled、staticLayers、overrides，各层含 enabled、variants、可选 salt。建议版本提交和回滚使用同一接口。当前约定版本历史最多 200 个，每份不超过 64 层、每层不超过 128 个变体，权重为 0–100 的整数，不要求权重和等于 100。staticLayers 沿用旧字段名，表示合入覆盖后的生效值，不能从这里反推清除后的静态权重。overrides 最多 1024 项，键限 `enabled`、`{layer}.enabled` 和 `{layer}.{variant}.weight`。键必须唯一指向已知字段，值必须与生效值相同，接受布尔值、整数及其规范字符串（`"true"`、`"false"`、`"0"` 至 `"100"`，不带前导零）。没有全局覆盖时 enabled 等于 staticEnabled。旧接口可接受的权重范围可能更大，启用版本功能前需核对历史，禁止浏览器默默截断。版本及运行、层、变体、事件、候选人代号采用 1–120 位字母数字和 `_.:-`，首位为字母或数字，不包含路径。

- POST /commands 的请求为 `{commandId,expectedVersion,action,changes?,targetVersion?}`。APPLY 提交部分差异 `{enabled?,layers:[{layer,enabled?,weights:[{variant,value}]}]}`，权重为非负有界整数，作用域和变体必须存在。ROLLBACK 只给目标版本，CLEAR 清覆盖。均须 allowedActions 放行、核对当前版本、服务端原子比较并写入，回滚也生成新版本。禁止拆成多个旧写模拟。
- GET /commands/{commandId} 与 POST 统一返回 `{commandId,state,version}`，state 取 PENDING、COMPLETED、REJECTED。已完成命令必须返回与 expectedVersion 不同的新版本，原号回查返回相同终态。完成仍回读当前版本，不承诺所有实例已收敛。409 保留草稿与当前值，重新确认前禁发。联调并发、丢失 ACK、过期命令、回滚权限、旧实例缓存和版本切换。

## 验收顺序

建议按以下顺序交接。每组向前端提供一个隔离环境、两个不同权限的测试主体，以及可复查的用例编号。以下均为上线前待完成事项。

|顺序|交付方和动作|允许接入的可检验条件|失败或撤回时的行为|
|---|---|---|---|
|1|网关和各资源服务收窄新增路由|直接请求和经网关访问都能区分无身份、普通用户、同范围管理员和跨范围身份。受限响应无公共缓存。仅合法角色还不足以读任意对象|所有提案入口继续关闭。先验证不能访问，再发放试点权限|
|2|观测平台提供 I1、I2，值班团队提供 I4 只读部分|可用一条采样命中请求核对服务顺序和时间窗，另有未采样、发布、空窗、低覆盖、无日志权限和脱敏日志样例|保留当前值与本标签记录，避免把历史缺口解读为恢复|
|3|广告服务和实验作业接通 I5、I6 读取|按原号查到真实目录状态。跨页无越权、漏项、重复或精度损失。可从一份报表核对一个完整生效区间和一次版本切换|分页与报表绑定可独立关停，未决命令仍需查询。版本读取已开时保持旧写关闭|
|4|事件、实验和广告分别试开提交|验证并发只有一个状态推进，同号同意图幂等、异参冲突，丢响应可查终态，撤权、滚动部署、依赖故障均无旁路。目录还要验证 14 种写与开户作用域|撤下相应提交开关，核对原号、审计和业务状态，不能用刷新、切换旧写或换号替代核对|
|5|前端平台与数据负责人独立批准 I3|明确采样、保留期、删除、限流和最小聚合阈值。检查原始收包无查询串、明细、身份和异常原文。拒绝额外字段，401/403 只停体验传输|采样率归零并移除发送键重建，接收端拒收。单独决定是否保留本地指标和聚合查询|

### 导入与核对

在仓库根目录运行 `uv run --script console/scripts/check-proposals.py`。脚本在隔离的 Python 环境中验证 OpenAPI 3.1 结构、端点表与功能键、必填参数和 JSON 示例、事件和实验的提交到原号回查，并检查四个反例。首次安装校验器需要下载依赖。检查不访问业务服务，也不修改前端或服务端运行时依赖。

草案提供全部必填参数的示例和 19 份 JSON 正文，包括 3 个 POST 的输入和 16 个查询或命令的输出，批次上报允许无正文。示例使用合成数据。联调时根据测试环境替换版本、编号和权限，切勿复制示例命令直连生产。

结构校验不能证明时间顺序、目标归属、配置一致性、意图幂等或真实授权。前端的正反向用例在 [扩展浏览器场景](../../../console/e2e-extensions) 和 [协议单测](../../../console/src/api/__tests__)。新增后端测试时请将事务、故障、跨主体和审计断言放在对应资源服务。

先对照接口所有者确认授权、错误、字段、时间口径与例外，再在隔离测试环境逐项启用读取。验证其他主体、过期授权、空数据和服务失败后，才评估开启写入或传输。对接记录必须区分浏览器模拟、真实宿主、真实下游及生产验证。关停时先阻止新意图，已有编号留给原命令核对。前端回退不撤销已提交动作。
