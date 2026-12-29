# 运行正确性后续详细设计

2026-12-29 · 设计与实施校正 · [改造方案与顺序](FOLLOW_UP_PLAN.md) · [待办来源](FOLLOW_UPS.md)

下文以 `f4552303` 可追溯的实现为基线。现有路径标出核对位置，实施结果、外部依赖和未通过项见[验收记录](FOLLOW_UP_RESULT.md)。配置来源、数据库迁移、实际权限和流量需到目标环境复核。本文不改变[已发布的可靠性契约](../../design/enterprise-reliability/CONTRACTS.md)。

## R1 部署可复现

**边界。** [启动脚本](../../../scripts/dev-local.sh)调用相邻 `dev-infra` 的 `recsys` 组件，项目内[应用编排](../../../docker/docker-compose.yml)使用 `apps` 与 `console`。先对比目标提交、工作区和原部署的覆盖文件，核对其中项目名、`--wait` 和端口绑定是否已落库。已有改动按归属保留。复用已通过 P4 核对的卷标识，若尚未切换则绑定当次实际批准的卷。禁止从旧目录名推导数据库归属。

1. 在 [dev-local.env.example](../../../scripts/dev-local.env.example) 仅说明非敏感参数和来源。项目名、外部网络、服务端口、回环地址、JVM 限额、镜像版本、健康等待上限及可选覆盖文件形成白名单。记录中央端口加载器与本地覆盖顺序。开发机的私有文件保持忽略，凭据只经已有安全机制注入。
2. 拟增 `scripts/check-runtime-config.py`，从内存解析两套 Compose 配置，仅输出项目、服务、镜像、挂载、网络、公开端口和非敏感开关。比对实际容器标签、卷挂载和数据库标识。缺卷、同名不同挂载、映射到旧卷、陌生端口占用、疑似另一个项目或可从外网访问时返回非零，停止后续启动。禁止写出完整环境、DSN、密钥或展开后的配置。
3. 先等待 PostgreSQL、Redis、Kafka、Nacos 健康，再启动八个 Java 服务与前端。按有效配置核对 Nacos 命名空间、组、服务和实际实例集合，剔除旧注册记录的影响。确认网关到引擎、行为、控制台及标题接口实际可达。探针调用只读依赖，不发会落曝光的请求。两次启动之间保留卷与数据，只重启目标范围。允许容器 ID、启动时间变化，其余差异须可解释。
4. 任一检查超时即停止新增流量，保留首次失败时间和差异。恢复上一版已核准的应用参数，重新核对外部网络和实际卷。勿以删卷、改项目名或启动 `legacy-infra` 绕过冲突。

## R2 开关从编排到实例

[前端 Dockerfile](../../../console/Dockerfile) 已定义参数，[构建解析](../../../console/src/config/features.ts)只认精确键。拟在 `docker/docker-compose.yml` 的 `console.build.args` 透传下表四项。修改它们需重建前端。`VITE_*` 将进入公开资源，不能包含密钥。

|构建参数|关闭态|验收方法|
|---|---|---|
|`VITE_CONSOLE_FEATURES`|空串|分别构建空集、未知键、单独写键、已批准读取组合。`incident-actions` 依赖 `incidents`，`catalog-writes` 依赖 `catalog-commands`，`experiment-commands` 依赖 `experiment-versions`|
|`VITE_CONSOLE_BUILD`|空串|启用体验发送时与批准构建完全匹配。非法、缺失值禁止发送|
|`VITE_EXPERIENCE_SAMPLE_RATE`|`0`|未批准时核对离开页面和切换身份后接收请求总数为零。不得借联调调成全量采样|
|`VITE_GRAFANA_URL`|空串|仅准入已批准地址，独立核验目标端登录和数据范围，不拼接凭据|

后端按域在 `gateway`、`console-api`、`rec-engine`、`advertiser` 等实际宿主显式映射核准变量。列出 `application.yml`、活动 profile、`spring.config.import`、Nacos 配置版本、环境注入和启动参数。对每个关键键在隔离实例做一次有冲突的非敏感取值实验，确认绑定值、是否需要重启及启动失败行为。下游直接读取的 `AD_CATALOG_*` 变量与 Spring 层级配置分别验证。禁止通过公网暴露配置端点。静态资源摘要、实际请求记录、权威库准入和所有可达实例的响应同时相符才算生效。任一实例漂移先摘流，保留只读及原号查询。

## R3 首次召回为空与容量

[编排器](../../../recsys-rec-engine/src/main/java/com/recsys/recengine/RecommendOrchestrator.java)在已看过滤前记录 `recsys.recommend.empty{stage=recall}`。[多路召回](../../../recsys-recall/src/main/java/com/recsys/recall/MultiChannelRecallService.java)可能因未获请求槽直接返回空列表，也可能只有个别通道超时。[资源控制](../../../recsys-recall/src/main/java/com/recsys/recall/execution/RecallExecution.java)限制慢、快、预取池及同一用户并发。[默认预算](../../../recsys-recall/src/main/java/com/recsys/recall/RecallProperties.java)为总期限和单路各 150 ms、预取 40 ms，先复核实际绑定。既有累计计数 4 不能说明哪条路导致首访失败。

**实验输入。** 选隔离用户、固定场景与有效 size，保持内容、已看、分桶、特征和服务版本不变。准备一组确定有充足候选的样本和一组合法空集。独立控制进程是否重启、结果键是否存在、下游是否已就绪。有条件使用新隔离命名空间，避免清共享缓存。每轮从新进程及首次请求前起算，记录启动、依赖连通、注册、首次接流和实际交付的时间顺序。不要先用 explain 预热被测路径。

|对照|观测与判断|后续处理|
|---|---|---|
|未就绪请求、就绪后首次、相同用户第二次|核对 Nacos 路由、连接建立、类加载、预取和各路首个完成时刻。确认缓存未命中和调用次数|依赖失败先修就绪准入。仅初始化耗时显著时，在独占环境试限并发、限时、不签发曝光的只读预热并对照首访改善与启动成本|
|冷键、热键、TTL 到期、短列表、Redis 故障|按窗口记录候选数、命中与旁路、PG 回源次数、在途、拒绝率、P95/P99 和恢复时延|核验[原资源预算](../../design/enterprise-reliability/C20_DESIGN.md)。下游不退出时仍占槽，禁止多层重试或全量预热|
|同用户并发、不同用户稳定流量、慢通道和队列饱和|区分 `user_rejected`、`admission_rejected`、`queue_rejected`、`timeout`、`late_result` 与成功空集，核对迟到任务退出和热点解除后的配额|有候选样本在健康且预算足够时首访应非空。注入过载时允许有据可查的部分结果，不能拖垮正常用户|

复用 `recsys.recall.execution`、`recsys.recall.duration`、`recsys.executor.queue.wait`、`recsys.executor.run.duration`、`recsys.recommend.cache` 与 `recsys.recommend.result.cache.events`。建议在召回路返回处按有限通道和结果枚举补完成次数、候选数分布，在请求级区分无可执行通道、无成功通道、成功空集与有结果，无法确认时保留未知。指标按同进程窗口增量计算，重启分段，用户、查询词、版本与 trace 不做标签。拒绝率以同窗尝试数为分母，按通道单列，不把未准入的请求计成通道超时。覆盖至少一个 TTL 及[本地告警](../../../docker/monitoring/alert-rules.yml)持续窗口。按实际副本数、CPU、内存、QPS 和连接预算记录负载拐点，正式容量目标仍待确认。

## R4 交互后缓存新鲜度

命中 [RecCache](../../../recsys-rec-engine/src/main/java/com/recsys/recengine/RecCache.java) 会跳过 [SeenItemsFilter](../../../recsys-rec-engine/src/main/java/com/recsys/recengine/filter/SeenItemsFilter.java)。默认 `db` 读 `user_behavior`，`replica` 读 `seen:{user}`，只有 CLICK、LIKE、PLAY、RATING 是正反馈。`IMPRESSION` 仅作对照。

1. 以第一次返回的目标物品为样本，分组执行纯曝光、点击、重复点击和全部候选已看。记录服务端接受时刻、所选数据源可见时刻、缓存剩余寿命、每次返回与命中状态。分别在生效前、生效后立即、TTL 中段、到期前后取样。副本组还须核对 [Seen 投影](../../../recsys-rec-engine/src/main/java/com/recsys/recengine/filter/seen/SeenProjectionService.java) 的 Redis 效果、PG 状态和消费位点。
2. 重复率按观察窗内仍返回目标物品的请求数除以同窗目标已生效、有其他合格候选的成功请求数。分母为零记缺测。分开报告接受至可见的传播延迟、可见后仍重复的持续时间、全量已看回退、读源故障和纯曝光重复。持久化同号交付重放单列，不参与新请求统计。
3. 若业务确认需要缩短容忍窗口，建议先在隔离范围试验命中复核。`SeenItemsSource` 增加可区分失败和真空集的读取结果，DB 通过 `EngineBehaviorMapper.xml` 仅按用户和有界候选集合批量查询，副本对候选作批量成员检查。交集为空才复用，交集非空则走完整召回和原过滤，禁止直接删项导致短单或重写已签发快照。保留全部已看时的回退策略。读源失败按原降级语义处理，单独计量且不回写未经验证的结果。
4. 高并发下另测“旧计算在新反馈后写回”。命中复核只能保证按读取时点判断。若改用版本失效，DB 版需由行为权威在同事务维护每用户变更版本，副本版需将集合变更和版本推进原子化。禁止仅用最大行 ID、时间戳或异步删键承诺强一致。读写沿用同次冻结版本，版本缺失、回退或重建期间旁路并隔离旧代。版本方案仅在确有权威来源且复核成本超预算时采用。回退先退出试点，保留原 TTL 与 S15 恢复能力。

## R5 测试时限与浏览器证据

[RecallResourceTest](../../../recsys-recall/src/test/java/com/recsys/recall/RecallResourceTest.java)设置 80 ms 总期限、20 ms 预取预算，有小于 250 ms 的墙钟断言。先按失败 XML 精确定位方法，核对超时发生在进入任务前、执行中还是结果收集后。测试预算与 R3 运行预算分别记录。

- 对同一提交、JDK 21、Docker 和相同资源限额，做独占与并发构建两组独立工作目录对照，避免同时清理同一 `target`。建议每组先跑 10 轮，留存首次失败 XML、排队、GC、CPU 限流和每轮结果。若热点拒绝、队列移除或迟到结果语义错误，先修执行器。若只有首次初始化抖动，分开验证冷启动与已就绪执行器的时限。
- 拟用进入业务、完成快路、慢路放行三个有界同步点验证顺序，测试在 finally 放行。保留真实总期限、超时后仍占槽、同用户拒绝与正常用户可用性。计费等锁复验可从 `ClickSettlementPostgresTest` 和 `ConversionSettlementPostgresTest` 入口按实际失败方法追踪，用真实阻塞会话和数据库时间判定先后，核对到期不扣、只释放一次。禁止靠重试转绿、延长生产预算或跳过慢测。
- 依据 [CI](../../../.github/workflows/ci.yml) 核对准确提交的各任务终态和 Surefire 报告。历史 1,713 项通过、9 项跳过来自分段运行。逐条标明跳过条件与是否有专项宿主执行，缺关键环境保留待验证。

**真实浏览器链路。** 复用 [自然](../../../scripts/test-natural-exposure.py)、[混排](../../../scripts/test-feed-exposure.py)、[沙箱广告](../../../scripts/test-sandbox-exposure.py)、[对账](../../../scripts/test-sandbox-reconciliation.py)和[点击转化](../../../scripts/test-click-conversion-ui.py)脚本。先核对每个脚本实际使用的宿主和替身。拟补 `scripts/test-runtime-flow.py` 在独占环境固定同一主体与测试用户，经真实网关和实际服务取证。浏览器不拦截 API。按以下三条链分别断言，禁止混计分母。

|链路|关联与验收|
|---|---|
|旧推荐和行为|`/recommend` → `GET /api/recommend` → `POST /api/behavior`。核对返回条目、每次新曝光号、原曝光和点击的用户/物品/分桶。重复合法同曝光 CLICK 仅保留一个业务效果。启用可靠行为模式时追到同库 Outbox、Kafka 分区/位点、实际 Seen 消费者、PG 处理状态和 Redis 成员。重复曝光与重复投递分开断言|
|自然与混排可见回执|在 `/api/sandbox` 下用 PUT 提交、GET 回查 `/natural-deliveries/{operationId}`、`/feed-deliveries/{operationId}` 和 `/natural-impressions/{receiptId}`。同号重试仍是原交付，离屏和隐藏不产生合格事实。同资格不同号回执核对首次接受、唯一事实与 Outbox。自然事件与旧行为流分开，不能用 Seen 消费证明自然事件已下游入账|
|广告与账务|`/feed` 与沙箱广告分别覆盖 `AD_SERVING_MODE=in-process` 和 `grpc`。丢响应、刷新、重登、切用户及重放后按资格、回执、预占、账本、投影核对。未达政策不收费，已捕获事实不重复。跨主体拒绝。使用受控测试账户，不涉及真实余额|

## B1 真实权限与接入边界

[共享旧 GET 清单](../../../recsys-platform/src/main/java/com/recsys/platform/security/ConsoleRoutes.java)、[网关规则](../../../recsys-gateway/src/main/java/com/recsys/gateway/security/GatewaySecurityConfig.java)和[资源判权](../../../recsys-platform/src/main/java/com/recsys/platform/security/ResourceAccess.java)为核对入口。复用 [B1～B5 接入说明](../console-renewal/BACKEND_RESULT.md)及[接口清单](../console-renewal/INTERFACES.md)。以实际映射与测试核准历史草案中的“缺口”。

1. 由环境负责人核对权限服务实际数据源、实例标识、数据库、schema、有效迁移版本及关系来源。历史 9 表与另一个实例 0 表仅提示可能连错。关系来源无法证明时暂停真实接入，不初始化或回填权限。
2. 每套部署一个可信组织和环境。启用 `RECSYS_SECURITY_ENABLED`、`RECSYS_EDGE_CASDOOR`，在网关与服务注入匹配的非默认内部凭据。核对 issuer、JWKS、audience、组织、组映射、SDK 地址与有界超时。`recsys.integration.scope` 限 1～48 位字母、数字、下划线或连字符。控制台和实验按 edge 场景、ADMIN 及 `v1/<scope>/<资源 UTF-8 的无填充 Base64URL>` 强一致判权。广告服务按独立域及原资源 ID 执行 `RECSYS_AUTHZ_MODE=enforce`，不能把 ADMIN 自动当成每个资源的 owner。
3. 准备已有授权、同组织无权、另一组织及已撤权主体。覆盖登录、过期、身份切换、撤权后旧页面重读、非 edge、绕过网关、授权超时和内部凭据不匹配。成功、拒绝及依赖失败分别核对浏览器、网关、服务、审计及零副作用。401/403 清受限数据，按契约隐藏的对象返回 404，依赖故障不放行。保留 14 个兼容 GET 的回归。
4. 迁移前逐域核对目标库、角色、版本、脚本摘要、已有对象和回退兼容。按对应模块手册安装单项缺失迁移，冲突即停。业务账号不持有迁移权限。默认读写开关关闭，禁止把一次登录成功当成资源授权通过。

## B2 观测只读

按[观测迁移手册](../../../recsys-console/src/main/resources/db/observation/README.md)核对控制台主库 `db/observation/V001__observation.sql`。外部投影角色仅写受托来源。`recsys.console.observation` 下分开启用 `traces`、`series`、`incidents` 与必要的 `logs`。`collect` 会写信号和事件，单独验证。`actions` 保持关闭。用户页面只读仍可能产生安全审计。

|路由与实现|可信输入及故障验收|
|---|---|
|`/observability` → `GET /api/console/traces/{traceId}`，`TraceController`|由采集方完成 `obs_trace` 的范围、时窗、根段和逐段资源清单，过期不晚于 Tempo。核对每段服务、父子、开始时间、授权和模板，完整校验后最多展示 300 段。引入缺段、错归属、跨组织、已过期和超时样本。不得返回原始标签或伪造完整树。Grafana 另验访问范围|
|`GET /api/console/system/series`，`MetricSeriesController`|Prometheus 使用固定服务与指标模板，合并直方图后算分位。以同窗点位对照毫秒、比例、缺测、无请求、发布 `obs_release` 与已结束目标周期 `obs_slo`。核对 `obs_feed` 新鲜度，过期、断源和覆盖不足分别失败或隐藏目标。不得补零|
|`/alerts` → `GET /api/console/incidents`、详情、日志、动作原号，`IncidentController`|核对检查键、`obs_duty`、`obs_log` 分类映射和单独日志/追踪权限。失效源隐藏日志，越权关联不得泄漏。换主体、筛选或行版本后旧游标不可复用。撤回优先关动作，保留事件号及查询|

## B3 目录和实验只读

**目录。** [目录手册](../console-renewal/CATALOG.md)对应 `CatalogSearchController`。`/advertiser` 和广告列表启用 `catalog-pages` 前，确认 `AD_CATALOG_PAGES` 在各节点一致。`GET /api/advertiser/search` 与 `/{advertiserId}/ad/search`（同前缀）先按授权集合筛选，再以数值 ID 跨两片归并。比对固定数据下全页并集和各片授权集合，含空授权、单边、交错 ID、删除、换 owner 和撤权。SDK 一次返回完整集合，超过 5,000 或无法排除上游静默截断时保持关闭。Redis 每主体最多 3 个快照、每份 5,000 项、5 分钟不续期。筛选、权限或当前页主行变化引发 409 时重查第一页，超额 429 不自动退回全量。跨库没有统一时点，变更期间不能宣称全局一致快照。

**实验。** 按[实验手册](../console-renewal/EXPERIMENT.md)核对 `db/experiment-version/V001__experiment_version.sql` 和 `db/ab-report-context/V001__ab_report_context.sql`。引擎、离线与控制台使用同范围主库，`ExperimentAuthority`、`ExperimentReportBinding` 和 `ExperimentContextController` 各用最小角色。

- 封旧实验写，排空未冻结交付、旧节点与 Redis 热覆盖。在副本比对固定用户的层、盐、权重、顺序、分桶和广告选择。仅无指针时允许一台无流量节点 bootstrap，成功后关闭。网关与引擎统一 `recsys.experiment.versions.enabled`，每实例唯一身份。`/experiment` 先验 `GET /api/experiment/versions`、单版和原号，旧写须拒绝。
- 核对实际路由与 `experiment_membership` 完整名单。以 DB 时间同实例、同启动 ID、同版本且相邻心跳间隔合规的片段，取所有接流成员交集。最后一点不外推。名单变化另起批次，未登记、旧节点、重叠或断跳的不可证明时段留空。配置有效区间不能证明某次实际交付用了哪个模型。
- `/reports/:category` → `GET /api/console/report/experiment-context?name=…` 同时要求实验与报表权限。验证同一次一致读冻结统计窗口和版本片段，按运行号及文件摘要发布。移除文件、同名异内容、切换当前版本后仍能区分无绑定 404、冲突 409、可信片段为空和正常历史。回退时保留原始版本、心跳及已发布摘要。

## B4 按域开放可靠写

沿用[控制台写过滤](../../../recsys-gateway/src/main/java/com/recsys/gateway/security/ConsoleWriteFilter.java)与[目录命令过滤](../../../recsys-gateway/src/main/java/com/recsys/gateway/security/CatalogProtocolFilter.java)。事件和实验的命令号在请求体，目录走请求头。客户端一次意图生成一个 UUID。丢响应、超时和服务中断后先按原号 GET。查不到时保留未决，禁止另起编号、清头或自动改走旧接口。每次回查按当前权限执行。

|域|写入及原子性|停写与恢复|
|---|---|---|
|事件|`POST /api/console/incidents/{id}/actions` 携带 `commandId,expectedVersion,action`，移交另带 `assigneeId`。核对当班、动作权和可移交人。认领/移交后 ACKNOWLEDGED，恢复后 RESOLVED。主库同事务冻结命令、条件更新、时间线和审计，版本竞争仅一方成功|关闭 `actions`，原主体 GET 同路径加 `/{commandId}`。核对 COMPLETED 或 REJECTED，提交前退出应整笔回滚。不得凭页面状态强行代办|
|实验|`POST /api/experiment/commands` 提交命令号、期望版本与动作。锁定当前指针并校验 `writable`，发布新版本与命令回执。版本冲突留拒绝回执，回滚也向前追加版本|先关 `experiment_head.writable` 再关 `versions.commands`。保留 GET 原号与当前版本，验证旧写仍拒绝。禁止重放 Redis 覆盖改写历史|
|目录|沿用 14 个写操作。开户只传 `X-Catalog-Command-Id`，其他另传 `X-Catalog-Advertiser-Id`。按 [C16](../../design/enterprise-reliability/C16_DESIGN.md) 的分片版本、命令、Outbox、步骤与目标恢复，按 [C17](../../design/enterprise-reliability/C17_RUNBOOK.md) 核对 Kafka、PG 投影和 Redis 待办|先停网关准入和 `catalog-writes`，再停服务准入，严格头与回查保留。开户按 `/api/advertiser/catalog-commands/{commandId}`，其他按 `/api/advertiser/{advertiserId}/catalog-commands/{commandId}` 查询。服务端同意图只读已完成结果，未决只由恢复实例推进|

目录切换前检查两片 `db/ad-catalog` 的 V001/V002、投影 `db/catalog-projection` 的 V001、control 为 ACTIVE、writer 身份唯一、来源及 Kafka 集群/主题一致。旧发布关闭，可靠模式开启，先封写并摘除旧节点，网关与每个可达服务严格头开启、准入关闭。逐台核对 `GET /api/advertiser/catalog-capabilities`，再先服务后网关开准入，前端最后启写。覆盖缺头、重复头、异参、不同主体、同号重放、双写竞争、分片停机、Kafka ACK 后宕机、投影提交后丢位点和滚动回退。恢复时按原步骤及事件身份逐项追平。任何一台仍可绕过就保持封写。

## B5 体验数据审批与停收

以[政策说明](../console-renewal/BACKEND_RESULT.md)、[迁移](../../../recsys-console/src/main/resources/db/experience/V001__experience.sql)和[分钟桶实现](../../../recsys-console/src/main/resources/mapper/console/primary/ExperienceMapper.xml)为准。浏览器[体验发送](../../../console/src/api/experience.ts)和服务端 `ExperienceController`、`ExperienceCleanup` 分开验证。

1. 每个单组织范围与构建绑定批准版本、用途、起止、允许路由模板、指标、采样率、主体与构建限额、最小事件数、保留期、最迟删除时间及删除延迟。审批角色独占政策变更。运行角色仅具读取政策、必要列行锁能力和分钟桶读写清理权。未获批保持发送键关闭、采样为零。
2. 先在独占库开 `cleanup`，验证撤销、过期、批量删除、数据库故障、恢复后复删，再以独立测试政策和合成事件测收发。`POST /api/console/experience/batches` 最多 32 KiB、20 条，按构建校验授权与精确采样率，禁止原始 URL、身份和额外字段。网关及主体额度逐实例核算，构建总量由 DB 行锁串行检查。同批全收或回滚，成功 204。无幂等键，浏览器和代理均不重试。
3. `GET /api/console/experience/summary` 仅返回有权读取且达到 EVENTS 门槛的完整 UTC 分钟聚合。覆盖不同率、无权限、跨分钟、并发限流、撤销与查询竞争。最多 32 个构建和 500 行。人数抑制或逐人删除需求出现时停止试点。
4. 紧急停收先将政策设为 PAUSED，再关网关批次准入、服务 `send`，移除浏览器发送键并重建。PAUSED 下仍需单独核对读取许可。REVOKED 禁读写，清理持续运行。到期取首次到期、接收桶结束加保留期和政策删除上限的最早值。超出批准清理延迟时范围内拒收。恢复副本先同步最新撤销清单并完成复删，再恢复读取。所有真实采样仍待批准和环境验收。

## ER-S22 A6 样本时序与特征

[样本作业](../../../recsys-offline/src/main/java/com/recsys/offline/GenAdCvrSamplesJob.java)目前按 `request_id + ad_id` 取最早转化，再读当前广告映射、类目及特征并随机切分。[输入 SQL](../../../recsys-offline/src/main/resources/mapper/offline/primary/AdCvrInputMapper.xml)分别使用 `now()`，没有点击时的特征版本。[历史 QA](../../qa/a5-r7-a6-full-flow-0901-1049/QA_REPORT.md)记录过负延迟、两次点击无验证集，以及两片 `ad.review_status` 缺失。先比对 `02_ad_schema.sql`、`04b_ds1_bootstrap.sql` 和两个目标分片实际列与约束。需要补列时由库负责人追加迁移，勿重跑整库初始化。先用隔离候选验证 `/api/search-ads` 确实能进评分阶段。

### 数据与处理契约

- 保留 `gen-ad-cvr-samples` 及 `--ad-event-table` 现有入口，拟增加明确的快照、观测截止 T、分割点 S、标签窗口 H 和源时区参数。无可信来源或时区的旧样本仅作兼容检查。按[日志核对手册](../../design/enterprise-reliability/C18_RUNBOOK.md)固定源身份，选择 `ad_event` 或 `ad_event_log` 一种。绑定一致的输入快照、已完整覆盖的水位 W 和缺口清单。时间列无时区时明确源会话时区后归一为 UTC。最大 ID 或最近一轮扫描结束不能单独证明 W。
- 拟由 `AdCvrInputMapper.java/.xml` 按稳定 `(ts,id)` 边界分批读源行，按来源、用户、请求和广告分组。业务归因建议先在隔离数据上试“一次转化归给窗口内最近一次有效点击，同刻按稳定源行号裁决”。真实使用前须确认 H、同刻裁决及多次转化政策。身份缺失、来源混合或歧义无法排除时隔离。每次转化最多归一条点击，二元标签仅取该点击的最早合法转化。保留分批边界上的历史候选，禁止按页截断归因。
- 点击 `c` 必须早于观察截止点，转化 `v` 要求 `c ≤ v < min(c+H,T)` 且在当时已可见。点击前转化单独计数，不得阻止选择后续合法转化。训练样本只用 `S` 之前已可见的信息，验证样本从 `S` 起。成熟条件为 `c+H ≤ min(W,该分区截止点)`。未成熟行显式记为删失或隔离，禁止作成熟负例。若保留 DFM 删失训练，单独声明其似然贡献，验证集只评估成熟样本。切分边界附近会共享标签的请求组整体隔离。
- `FeatureAssembler.FEATURE_ORDER`、广告到 item 的映射、类目、用户和物品特征均须有点击时可见的版本。建议由广告服务在原决策时留受控特征快照引用，离线按引用读取不可变输入。历史回放只能用生效且当时已可用的快照，晚到修订不得穿越。现有源表不能证明这一点时拒绝正式样本，避免用现时 Redis 填历史。新快照需独立批准字段、访问权和保留期限。
- [质量作业](../../../recsys-offline/src/main/java/com/recsys/offline/DataQualityJob.java)拟输出各分区行数、正负与删失数、丢弃原因、特征覆盖和源摘要。保留样本列 `converted,delay_days,elapsed_days,user_id,item_id,category,<特征>,split`，另附版本化清单和受限行级关联记录。按稳定排序写临时目录，完成后校验行数与内容摘要再发布。中断只从相同输入快照继续，否则新开运行。SQL 归所属 Mapper XML，新增表和每列有注释，不改已执行迁移。

**V21 固定用例。** 以 `AdCvrSamplesPostgresTest`、`SyncAdEventLogPostgresTest` 为入口，构造点击前后各一个转化、同秒多点击、同请求不同用户、窗口右端、未来点击、晚提交小 ID、未来特征、跨页及未成熟点击。原表和读仓分别运行，同源完整快照输出一致。重跑比对业务行与拒绝计数，输入错配不得覆盖上一次有效输出。

## ER-S23 A6 训练、导出与在线版本

[train_dfm.py](../../../recsys-offline/train/train_dfm.py)当前重做随机切分、从全部类别建词表、截断负延迟，且 `best_state` 为空仍可进入导出。按以下顺序修改并新增 Python 失败用例。

1. 读取 S22 清单并核对样本摘要，使用已有 `split`。仅训练集拟合词表，未知类别映射 OOV。检查两侧总体与各类门槛、空集、标签、时间、稀疏 ID、特征和精度。未转化哨兵 `-1` 仅用于相应分支。已转化要求 `0 ≤ delay_days ≤ elapsed_days`，拒绝用裁剪掩盖脏值。门槛须基于批准数据规模和用途，不沿用两行 QA 作为有效训练。
2. 逐批核对 loss、梯度、验证指标和预测有限性。缺 best model、NaN/Inf、空 valid、预期类别缺失、评估未达标或推理校验缺依赖均非零退出，不触碰当前制品。记录训练代码提交、依赖、随机种子、数据版本与窗口、特征顺序、词表、指标及最佳轮次。
3. 在独立版本目录生成 ONNX、schema、vocab 和含各文件摘要的 manifest。沿用 `dense[N,5] float32`、`sparse[N,3] int64`、`pcvr[N,1]` 契约。检查自包含、输入输出名与形状、批量边界和 [DfmCvrService](../../../recsys-ad/src/main/java/com/recsys/ad/DfmCvrService.java) 对同一固定样本的概率范围及误差。验收前冻结容差，整套通过后才允许生成引用该版本的镜像或切换只读制品目录。缺件、混版和重启失败均保留上版。
4. 以 [AdPipeline](../../../recsys-ad/src/main/java/com/recsys/ad/AdPipeline.java) 实际采用的逐候选分数为证。核对 `AD_CVR_DFM_ENABLED`、`AD_UPLIFT_COLLECTION_ENABLED`、`AD_UPLIFT_SCORING_ENABLED` 与实际服务模式。可选模型未提供且功能关闭时标为未启用。预期启用却缺文件、校验失败、模型未就绪或未产生对应候选分数时，保留既有回退并阻断该版本放量。记录来源、实际版本、回退原因及获准的隔离评分对照。不靠修改日志级别、开采集或仅检查 classpath 声称装载成功。

## ER-S24 有效点击实验与质量复验

### 来源和计算

[旧曝光记录器](../../../recsys-rec-engine/src/main/java/com/recsys/recengine/experiment/ExposureLogger.java)异步写 `IMPRESSION`，表示旧交付口径。[自然事实表](../../../recsys-behavior/src/main/resources/db/natural-exposure/V001__natural_receipt.sql)约束 `traffic_class='SANDBOX'`。[报表 SQL](../../../recsys-offline/src/main/resources/mapper/offline/primary/AbReportMapper.xml)当前直接按桶数 IMPRESSION 和 CLICK。三者均不能单独提供正式可见曝光实验。先在隔离数据验证统计过程。正式收益结论要求另行批准真实来源、权威曝光和点击关联契约，不能把沙箱改标签转正。

1. **冻结实验输入。** 事前指定基线 `v1`、对照策略 `onnx`、随机化单位、流量来源、场景、版本、起止、点击归因期、最小可检测效应、显著性与功效、最小样本、污染和回退阈值。禁止在指定基线缺失时自动选择最大桶。按 UTC 左闭右开窗口分别保存源水位、补洞状态、预实验窗口、代码和版本证据。最后曝光的点击归因期未被水位覆盖时标记未成熟。
2. **连通实际打分。** [OnnxRankService](../../../recsys-rank/src/main/java/com/recsys/rank/OnnxRankService.java) 受全局 `recsys.rank.strategy=onnx` 装配条件限制。先验证两个分桶能在同一发布批次调用目标策略。[RankRouter](../../../recsys-rank/src/main/java/com/recsys/rank/RankRouter.java) 已计 requested、served、reason。拟在兼容现有 rank 接口下将本次选择及制品版本随结果传到编排器，按交付/资格保存受限关联记录。缓存复用时必须能追溯产生候选时的实际策略，缺证据先将试点双臂同时旁路并重测容量。不得用进程级比例或曝光当天的当前版本回填单次结果。
3. **有效分母与分子。** 分母按同范围、同来源唯一已接受的合格曝光身份去重。分子仅计与该曝光主体、物品、窗口匹配且服务端验证有效的首个 CLICK。每个曝光最多一次。无法精确关联、伪造桶、重复投递、窗口外、影子与测试流量按原因计数。分别核对源事实、消费结果、可统计记录，保证 `0 ≤ 点击 ≤ 曝光`。报告 `requested=onnx` 但实际回退的可审计曝光比例和证据缺失比例，保留其原分组，避免事后选样。
4. **重算和展示。** [AbReportJob](../../../recsys-offline/src/main/java/com/recsys/offline/AbReportJob.java) 与 [AbStats](../../../recsys-offline/src/main/java/com/recsys/offline/AbStats.java) 保留旧 CSV 读取兼容。正式统计用同一首曝光 ITT 用户集计算 raw 与 CUPED，跨桶用户保留首桶并报告污染，协变量只来自实验前不重叠窗口。记录各桶人数、曝光、点击、CTR、覆盖、θ、调整值、方差、置信区间、lift 及检验方法。按用户随机化时须按用户估计不确定性，不能把同一人的多次曝光当独立样本。零分母、零基线导致的不可算值留空。证据缺失、污染或回退超限、样本不足时禁止收益判定。
5. **V22 对照。** 固定含有效点击、重复回执、晚到、跨桶、同号恢复、空基线和 fallback 的样本，独立计算逐用户明细与汇总。相同输入重算一致，补齐迟到数据另起运行号，经 B3 冻结摘要，不覆盖原报告。既有页面结构为 [router](../../../console/src/router.tsx) → `/reports/ab-report` → [ReportViewer](../../../console/src/pages/reports/ReportViewer.tsx) → [AbViz](../../../console/src/components/reports/viz/AbViz.tsx)。如需新增结论状态，先按项目流程完成前端方案审查与批准，核对加载、空窗、证据不足、摘要冲突和失权状态，验证旧 CSV、令牌与浏览器截图。本稿不改界面。

### A5、R7 和 A7

|能力|验证与停止条件|
|---|---|
|A5 多触点|`AttributionJob`、`MultiTouchAttribution`、`AdAttributionMapper.xml`。构造多用户、多转化、乱序和重复触点，固定回看窗口，验证每个可归因转化的信用和为 1，核对 CTA/VTA、跨广告分摊及不同时间窗稳定性。无触点单列，历史单转化只能证明链路|
|R7 区分度|`BuildFeaturesJob` 先物化 `feat:user:*` 与 `feat:item:*`，核对覆盖和实际候选特征差异，再经 `BanditStatsJob` 和 `BanditScorer` 比较固定请求的加成分布、并列率与排序。以缺模型回退和同特征输入作对照。所有分项相同需定位特征、权重或模型，不直接认定探索有效|
|A7 随机双组|`UpliftAssignmentService`、`GenAdUpliftSamplesJob`、`train_uplift.py`、`UpliftService`、`BiddingService`。先核对 `ad_uplift_assignment` 与独立 `ad_conversion_fact` 是否有获批真实数据。仅在采集批准后校验随机单位、propensity、两臂正例、成熟期及 control 无展示/曝光/扣费，独立 outcome 按事件号去重。按用户隔离验证 AUUC、Qini、IPW 和分段稳定性。评分需另行批准，CPC/CPM 公式不变，负增量与缺模型按原契约处理。无真实数据只保留合成契约证据|

## ER-S25 联合恢复演练

按 [V23/V24](../../design/enterprise-reliability/VALIDATION_PLAN.md) 组织。输入为新旧镜像与客户端、事件版本、受控配置和密钥版本引用、数据库备份、消息保留边界、消费者组位点、Flink checkpoint 与待办清单。先验证目标与共享环境隔离、禁止对外发送或真实收费。复用数据库恢复演练中的对象和内容核对，另做跨组件一致性验证。

1. **V23 共存与回退。** 在两种广告宿主模式分别制造 CPM、CPC、CPA 的预占中、等待回执、已提交丢响应、待发布及待投影记录，覆盖跨午夜和旧客户端。按账户、币种和原预算日封住旧签发，核对期初及未决义务，再允许唯一权威接纳新命令。旧事件不能触发第二次收费。触发回退时先停新签发，保留回执、原号回查、到期释放、Outbox 与投影。无可靠期初时只测隔离新账户。
2. **V24 输入恢复。** 记录故障时刻及每个源最后确认提交点。新建隔离恢复目标，先恢复库与兼容的配置/密钥版本，核对迁移与身份范围，应用最新撤权及删除清单。逐一比对 Kafka 集群、主题、分区、最早保留位置与原进度。缺历史时停止该流，按原身份从权威源补发或受控重建，禁用静默跳到最新。
3. **断点与续办。** 注入数据库提交后发送前退出、broker ACK 后标记前退出、投影提交后位点提交前退出、分片暂停、Redis 丢集合、Flink 重启及旧租约迟到。按[行为恢复](../../design/enterprise-reliability/BEHAVIOR_EVENTS_RUNBOOK.md)、[目录生产](../../design/enterprise-reliability/CATALOG_EVENTS_RUNBOOK.md)、[目录投影](../../design/enterprise-reliability/C17_RUNBOOK.md)、[日志核对](../../design/enterprise-reliability/C18_RUNBOOK.md)、[窗口恢复](../../design/enterprise-reliability/C19_RUNBOOK.md)逐域处理。保留原事件身份、租约、预算和隔离原因，禁止用清空位点或重写账本消除差异。
4. **准入结论。** 逐账户、资格、回执、业务日核对 `ad_budget_account`、有效预占、三类账本、Outbox、Inbox 和投影，满足 `held + charged ≤ limit`，每资格最多一次收费，跨日按冻结的 Asia/Shanghai 预算日结算。未决逐笔有去向，排空后无遗漏、无重复、无无法解释的余额差异。核对自然事实、目录版本与墓碑、Seen 和实时特征的覆盖。RTO 从故障开始到恢复可用并完成必要对账，另列积压清零耗时。RPO 按各源最后可证明的连续恢复点计算时间差和丢失记录数。与批准目标比较。目标未定、任一差异未解释或恢复点未知时不建议切换。

## 验证入口

以下为后续执行命令，本稿未运行。独占测试环境需 JDK 21、可用 Docker、既有构建依赖。执行各组后先保留本轮测试报告，再执行下一组。脚本的模拟依赖和实际消费边界须逐项注明。

```sh
mvn -B -pl recsys-rec-engine -am test -Dgroups=recall-resilience -Dsurefire.failIfNoSpecifiedTests=false
mvn -B -pl recsys-console,recsys-advertiser,recsys-rec-engine,recsys-offline -am test \
  '-Dtest=ConsoleIntegrationHttpTest,ObservationPostgresTest,ExperiencePostgresTest,CatalogHttpPolicyTest,AdvertiserRepositoryPostgresTest,Experiment*Test,ReportPublicationPostgresTest' \
  -Dsurefire.failIfNoSpecifiedTests=false
mvn -B -pl recsys-offline,recsys-ad -am test \
  '-Dtest=AdCvrSamplesPostgresTest,SyncAdEventLogPostgresTest,DataQualityPostgresTest,DfmCvrServiceTest,AbReportJobTest,AbStatsTest,MultiTouchAttributionTest,UpliftSamplesPostgresTest' \
  -Dsurefire.failIfNoSpecifiedTests=false
python3 scripts/verify_contracts.py
python3 scripts/check_persistence_boundaries.py
python3 scripts/check_public_errors.py
bash scripts/check_onnx_selfcontained.sh
```

随后跑受影响的真实浏览器脚本、钱链路及行为/目录/流式专项，最后执行 `mvn -B -e clean verify` 和目标提交的 CI。模型门禁须另跑新增 Python 负例与真实 ONNX 加载。`-Dsurefire.failIfNoSpecifiedTests=false` 仅用于兼容上游模块，须逐类确认实际执行。若更改界面，按 [console/package.json](../../../console/package.json) 运行令牌、lint、类型、单测、构建及 Playwright 并检查截图。验收记录分列测试输入、注入故障、业务结果、恢复后差异、适用范围及未验证项。
