# Docker 部署后修复计划

2026-12-29 · 原设计 · [本机实施记录](RESULT.md) · 基线 [5ca598e6](https://github.com/lirji/recsys/commit/5ca598e6bf7d3ef0cfe4ac09d58905258a04770d) · 本机 Docker Desktop

**先修推荐缓存，再在独立窗口切换 PostgreSQL。** 两者可以并行做隔离验证，交付和回退分开。缓存问题能直接改变用户收到的列表和曝光记录。数据库有排序不一致风险，当前没有证据表明已经发生数据丢失或索引损坏。

原设计阶段仅盘点、设计。下列代码、开关和运维工具均为拟议变更。保留原有未提交文件，原计划阶段不改业务逻辑、迁库、切流、升级平台或启动真实采样。

## 接续实施顺序

|批次|工作与依赖|通过条件|
|---|---|---|
|C1|以当前实现补缺陷测试。和 P1 的库盘点可同时做|旧实现能稳定复现条数串用、查询污染及策略被跳过。记录现有分桶、曝光和 Redis 故障行为|
|C2|在引擎统一缓存准入、键、值校验与交付限制。依赖 C1|两种实验模式、自然候选与混排、真实 Redis、容量与故障用例通过|
|C3|更新缓存诊断和文档，按同一套 Docker 参数只换受影响应用。依赖 C2|浏览器与网关实测，确认缓存命中、实际返回条数及曝光同源。数据库与其他服务不变|
|P1～P2|按[数据库方案](POSTGRES_COLLATION.md)只读盘点，备份并在新卷隔离恢复|两个业务分片及权限库完整，恢复耗时、对象、内容、约束、排序、ACL、回退路径均有记录|
|P3～P4|在独立维护窗口封写，最终同步与切换。依赖恢复演练和当前应用基线稳定|复核新连接、再次启动的卷归属和真实业务链路，旧卷可追溯，明确恢复写入的时间点|

后续候选见[未完成工作与优化清单](FOLLOW_UPS.md)。这些候选与本次两项修复分别排期。

### 实施边界

C1、C2 先在隔离环境完成，C3 再验证本机部署。P1 先复核实时清单，P2 在独立卷演练，P3 涉及停写、实际卷映射与相邻仓库，需与维护范围一致。后续待办没有并入这两个修复。缓存与数据库变更分别提交、分别发布，禁止用一个应用回滚同时回退持久数据。

## C1 证据与复现

上轮本机部署验证中，同用户、同 `feed` 场景，先取 10 条再请求 `size=3` 曾收到 10 条。`explain=true` 绕过缓存后可取 3 条。另有冷启动时召回为空的现象，不能据此判断缓存问题已消失。本轮只读核对代码与运行指标，没有为了复现再调用会落曝光的接口。

|位置|现状和影响|
|---|---|
|[RecommendRequest](../../../recsys-common/src/main/java/com/recsys/common/dto/RecommendRequest.java)、[RecommendController](../../../recsys-rec-engine/src/main/java/com/recsys/recengine/RecommendController.java)|省略、零或负 `size` 归一为 10，空白场景归一为 `feed`。`q` 非空白会驱动查询。策略覆盖可独立于 explain 使用|
|[RecCache.key/get/put](../../../recsys-rec-engine/src/main/java/com/recsys/recengine/RecCache.java)、[RedisKeys.recCache](../../../recsys-common/src/main/java/com/recsys/common/constant/RedisKeys.java)|普通键只分用户和场景，版本键另分实验版本，两者都没有请求条数。较大的旧列表会超发，较小的旧列表也会让大请求少取|
|[RecommendOrchestrator.compute](../../../recsys-rec-engine/src/main/java/com/recsys/recengine/RecommendOrchestrator.java#L163)|第 185～198 行命中后整单签发曝光并返回。第 380～382 行只判断旧交付和非 explain。带词的 `/api/recommend`、`/api/search` 或混排自然结果可能写回同场景的普通键。策略覆盖在读缓存之后才生效，且可能污染后续请求|
|[FeedOrchestrator](../../../recsys-rec-engine/src/main/java/com/recsys/recengine/FeedOrchestrator.java#L77)、[自然候选](../../../recsys-rec-engine/src/main/java/com/recsys/recengine/exposure/NaturalDeliveryService.java)、[混排续办](../../../recsys-rec-engine/src/main/java/com/recsys/recengine/feed/FeedDeliveryService.java)|旧混排取自然列表与目标条数的较大值。持久化交付另有截断去重，但不能补回由小缓存漏掉的候选。各路径共用计算入口|

**建议按有效条数精确分键。** 只在命中后截断不能处理 3 → 10。为所有请求缓存最大列表会改变召回量、重排和耗时。当前召回预算是 `max(size × 20, 200)`，重排也直接使用 size，不保证大列表前缀等于独立小请求。先固定输入和同一批候选验证，避免把排序变化误判为缓存故障。

### C1 先写失败测试

在 `recsys-rec-engine/src/test/java/com/recsys/recengine/` 新增 `RecommendCacheContractTest` 和 `RecCacheRedisTest`。沿用 [NaturalCandidatesTest](../../../recsys-rec-engine/src/test/java/com/recsys/recengine/exposure/NaturalCandidatesTest.java) 的真实编排，固定召回、排序和时钟相关输入，用可辨识的候选集与调用计数判定是否重算。Redis 测试用独占容器，HTTP 测试用隔离的曝光记录器。不要拿共享用户反复发请求，也不要清空共享 Redis。

1. 给同一主体、用户、场景足够的可投候选，分别跑 `10 → 3 → 10 → 3` 及相反顺序。先确认旧键复现错误，随后在新实现断言每次实际列表、命中次数和曝光集合。
2. 让带词请求先产生一组普通推荐不会产生的结果，再发同用户同场景的无词请求。再反向预热普通缓存，带显式 rank、rerank、recall 覆盖分别发请求，断言覆盖真正到达下游。保持 `explain=false`，避免现有旁路掩盖问题。
3. 并发测试对两个请求使用屏障，让两次计算按相反顺序写回。检测后续读到的列表、分桶和曝光，不能只断言 Redis 存在键。

## C2 推荐缓存设计

### 一次计算只做一次准入判定

在 `RecommendOrchestrator.compute` 中先用已有的 `experimentService.freeze(version)` 冻结版本。由 `RecCache` 的不可变请求描述保存规范化后的用户、场景、请求条数和 `frozen.pinnedVersion()`，读写复用同一描述。保留 `legacyExposure` 对写入与交付的独立限制。

|请求|读缓存|回写|交付|
|---|---|---|---|
|普通自然推荐，符合准入|是|仅旧交付且列表合法满额时写|每次生成本次 trace 和全新曝光 ID，按最终列表记录一次|
|持久化自然候选、混排续办，符合准入|是，限定冻结版本|否|只返回候选及原分桶，去除旧曝光身份，不调用旧曝光记录器|
|任意非空白查询、`explain=true`、`StrategyOverride.of(...)` 非空|否|否|保留原计算、解释和交付语义，不能把查询词写到缓存或指标标签|
|缓存关闭、请求超出缓存预算、无法安全编码的场景|否|否|只旁路结果缓存，保持原接口协议与既有回源保护|

`/api/search` 空白词在当前 DTO 中按无词处理。若要求此路由永不缓存，应显式传递入口意图或先确认空词契约，不通过判断 `scene=search` 推断入口。此次只按既有有效查询语义判断。

### 键、值与容量

- 建议新前缀 `cache:recommend:v2`，分两种形状 `...:legacy:<userId>:<size>:<scene>` 和 `...:version:<version>:<userId>:<size>:<scene>`。固定结构、十进制数值、版本和场景按 UTF-8 分别做无填充 Base64URL 编码。场景非空时保留原大小写和内容。新前缀不与任意旧场景拼接碰撞。当前每个 Redis 空间只服务一个部署范围，共库前必须增加可信范围隔离。
- `size` 使用请求归一值，不用实际返回条数。缓存值保存结构版本、完整请求描述、候选列表和 `bucketTag`。列表不保存交付身份、trace、解释或原始查询词。读取时逐项比对描述，本轮仅接受正好满额的列表，校验元素有效、分桶字段合法且没有旧曝光身份。错版本、错用户、错场景、错条数、无效 JSON 和旧格式均视作未命中，不把可疑值直接裁剪后返回。
- 实际可用候选不足时允许少于请求条数。建议短列表本轮直接返回并跳过回写，防止部分降级结果占满 300 秒。需要同时验证候选本来就少时的回源开销。空结果不缓存。正常满额结果沿用 [recsys.cache.rec-ttl-seconds](../../../recsys-rec-engine/src/main/resources/application.yml#L280)，命中不续期。仅旧交付允许写，故障不重试、不反向删除可能已由其他请求更新的键。
- 新增 `recsys.cache.result-enabled` 作为结果缓存紧急旁路，缺省保持原有启用行为。首轮建议仅缓存 `3、5、10、12` 四档，覆盖本次复现、[既有 5 条集成测试](../../../recsys-rec-engine/src/test/java/com/recsys/recengine/RecommendIntegrationTest.java#L131)、[推荐页默认 10](../../../console/src/pages/online/RecommendConsole.tsx#L50) 和 [混排默认 12](../../../console/src/pages/online/FeedConsole.tsx#L36)。采用可配置且数量有界的集合，其余合法条数正常计算。先用真实流量分布复核这四档的命中覆盖。场景限定为受控集合，首轮按 `feed、search、detail-related` 试验。上述取值为试点建议，不修改 HTTP 默认值或限制前端可输入范围。
- 缓存空间按 TTL 窗内活跃用户 × 可缓存场景 × 条数档位 × 并存版本 × 实测单键占用估算。过渡期另算旧键。与原方案对比 Redis 峰值、失效回源、下游在途量、拒绝率、端到端 P95/P99。若非主流条数或短列表旁路导致回源过载，先收窄灰度并复核准入，不直接扩大缓存范围或绕开现有召回限额。

### 交付顺序与兼容

1. 命中和未命中进入同一个交付准备步骤。新计算若超过上限，按原顺序只保留前 `size` 项，记录异常并跳过缓存。限制必须发生在 `deliveryItems`、解释计数、曝光记录和持久化签发之前。不要在 Controller 或页面上截断已记录的曝光。
2. 旧交付无论是否命中都使用本次 trace、重新签发曝光 ID，`ExposureLogger.log` 只消费最终交付集合和该次候选对应的分桶。自然候选不产生旧曝光。保留现有交付的去重、资格及回查语义，不重写已登记的快照。
3. 使用冻结版本直至写回完成。V1 请求迟到只写 V1，不能被 V2 命中。未切换版本权威的部署仍受旧配置变更与 TTL 的一致性限制。旧键仅自然过期，不双写、不回读、不全库扫描。混部时旧实例仍有原缺陷，验收必须明确命中的实例并最终排除旧流量。

### C2 文件和观测

|修改处|拟落实内容|
|---|---|
|[RedisKeys](../../../recsys-common/src/main/java/com/recsys/common/constant/RedisKeys.java)、[RecCache](../../../recsys-rec-engine/src/main/java/com/recsys/recengine/RecCache.java)|收口键生成、请求描述、载荷、TTL 与失败处理。将仓内读写调用迁往完整描述，消除不带条数的调用路径。过渡期旧公共辅助方法可弃用，核对引用后再移除|
|[RecEngineProperties.Cache](../../../recsys-rec-engine/src/main/java/com/recsys/recengine/RecEngineProperties.java#L227)、[application.yml](../../../recsys-rec-engine/src/main/resources/application.yml#L279)|绑定开关、场景与条数集合，启动校验正整数、去重、档数上限、TTL 和空集合含义。空集合安全旁路。验证实际生效配置来源及覆盖优先级|
|[RecommendOrchestrator](../../../recsys-rec-engine/src/main/java/com/recsys/recengine/RecommendOrchestrator.java)|移除分散的布尔条件，统一准入、命中校验、交付与指标。保留旧 API 的容错及持久化入口在依赖失败时抛错的差异|
|[ExperimentVersionCacheTest](../../../recsys-rec-engine/src/test/java/com/recsys/recengine/experiment/ExperimentVersionCacheTest.java)、[NaturalCandidatesTest](../../../recsys-rec-engine/src/test/java/com/recsys/recengine/exposure/NaturalCandidatesTest.java)、[FeedDeliveryPostgresTest](../../../recsys-rec-engine/src/test/java/com/recsys/recengine/feed/FeedDeliveryPostgresTest.java)|更新受影响的模拟与断言，保留真实 PostgreSQL 的持久化重试、快照、去重和分桶覆盖|

保留 `recsys.recommend.cache{result=hit|miss}` 和 `recsys.recommend.duration`。只有通过校验才算 hit。读失败或无效载荷计一次 miss，另记原因。建议旁路、无效条目、读写异常、候选不足、超额保护分别用有限枚举统计，旁路不进命中率分母。不得用用户、原始场景、版本字符串、请求 ID 或查询词作标签。必须能区分召回为空、真实不足、主动旁路及 Redis 异常。

本机 Prometheus 已加载[推荐与缓存告警](../../../docker/monitoring/alert-rules.yml#L63)。P99 超过 200 ms 持续 5 分钟、结果缓存查询超过每秒 1 次且命中率低于 10% 持续 10 分钟时分别告警。计划中的额外原因需单独计数，现有规则会把 `recsys_recommend_cache_total` 下所有序列都算入分母。灰度对比相同请求分布下的命中率和可缓存请求占比，观察窗口要覆盖预热、TTL 过期及告警持续时间。低流量未触发告警不能证明通过。这些是本机告警配置，生产目标另行核实。

### 保住既有测试的实际覆盖

- [RecommendIntegrationTest](../../../recsys-rec-engine/src/test/java/com/recsys/recengine/RecommendIntegrationTest.java#L131) 使用隔离的 PostgreSQL、Redis 和 MockMvc。保留 `size=5`，断言第一次确有 5 条、结果键 TTL 正常、第二次命中指标增量为 1 且不再调用召回。仅比较列表相同和曝光 ID 不同，无法排除两次重新计算。新增跨条数 HTTP 用例，使用独立用户避免串键。
- 版本单测现用 `home`，候选单测现用 `size=2` 且只返回 1 条。测试内显式准入测试维度或改为受支持的维度。将有效满额命中、短列表不回写、Redis 载荷带旧身份判无效、交付层防御性去掉旧身份拆开验证，不能让旁路后仍为绿色的测试掩盖命中逻辑。

## C3 诊断与验收

### 用户 360 诊断

[UserProfileService](../../../recsys-console/src/main/java/com/recsys/console/user/UserProfileService.java#L123) 对裸键 `cache:rec:<userId>` 做 EXISTS，实际写入还带场景或版本。[UserRealtimeRedisTest](../../../recsys-console/src/test/java/com/recsys/console/user/UserRealtimeRedisTest.java#L56) 人工造裸键使测试通过。建议停止裸键探测。无场景、版本及条数上下文时返回 `recCached=null` 表示未知，保持实时画像成功，偏好、序列和已看数照常展示。[返回类型](../../../recsys-console/src/main/java/com/recsys/console/user/UserProfileView.java#L69) 和 [User360](../../../console/src/pages/project/User360.tsx#L235) 已支持空值。同步契约注释及成功、故障两组测试，确认序列化结果及页面的“未知”状态。页面现有标签仍含旧键名，后续若调整文案，建议只写“推荐结果缓存”，单独验证界面。不要按用户扫描 Redis。若后续需要精确排障，另定带完整请求维度的授权诊断接口。

### 测试矩阵

|用例|验收标准|
|---|---|
|同用户同场景、固定候选充足，两种条数交错，旧键预热，普通及冻结版本各跑一次|每个新维度首次 miss，重复 hit。`10 → 3 → 10 → 3` 返回相同序列的条数，反向亦然。不同用户、场景、冻结版本相互隔离|
|省略、零、负数、空场景、空白词、未准入档位、含分隔符及非 ASCII 的允许值|有效值一致才共享。推荐默认 10 条、场景 feed，搜索和旧混排缺省场景为 search，旧混排未指定条数时沿用自然结果长度。未准入保持正常计算，无碰撞|
|搜索、推荐带词、混排带词、解释、三类覆盖及其组合|两种先后顺序都不读写普通结果缓存。原普通键内容和 TTL 到期时刻不变。解释最后阶段计数与交付一致|
|短缺、空结果、超额、旧载荷、错描述、非法条目、Redis 超时、重启与过期|缺多少按实返回，不填充或复用错误结果。新值只写合法满额列表。超额在签发前限制，坏键不抛给调用方。故障恢复后可重新缓存|
|并发大小请求、切换实验、回滚后再读、旧请求迟到|不同条数和版本的结果与分桶一一对应。每次旧交付曝光 ID 独立，记录的自然列表等于该次自然交付。混排含广告另验总上限和频控，不变更旧混排的曝光定义|
|持久化自然、混排及同号重试|候选读取不产生旧写入和旧曝光。交付表与返回快照一致。重试仍读原快照，不能因缓存换版重新签发|

实施时先跑定向回归，再用 JDK 21 和 Docker 跑全量门禁。检查 Surefire 报告确认各类确实执行，Testcontainers 跳过不算验证通过。

```sh
mvn -B -pl recsys-rec-engine,recsys-console -am test \
  -Dtest='RecommendCacheContractTest,RecCacheRedisTest,RecommendIntegrationTest,NaturalCandidatesTest,ExperimentVersionCacheTest,FeedDeliveryPostgresTest,UserRealtimeRedisTest,UserProfileFailureTest' \
  -Dsurefire.failIfNoSpecifiedTests=false
mvn -B -e clean verify
```

### 灰度与退出

1. 同步[架构](../../02-架构设计.md)、[关键技术](../../03-关键技术点.md)、[指标说明](../../04-系统能力.md)的键、旁路及诊断语义。按 [CI](../../../.github/workflows/ci.yml) 补跑受影响的曝光链路和契约检查。
2. 记录当前应用镜像 ID、实际 Compose 项目名 `recsys`、回环地址、JVM 参数和启动配置。本机使用了未入库的 `.dev/docker-5ca598e6/compose.local.yml`。按新提交生成并复核对应覆盖文件及构建上下文，确认没有把其他工作目录改动打包。用 `docker compose config` 的脱敏结果比对挂载和网络。只重建并以 `--no-deps` 替换 `rec-engine` 和受诊断修改影响的 `console-api`。不要顺带重启数据库或其他基础设施。
3. 隔离测试用户，预先证明候选充足。从网关验证冷、热、过期、互换条数、带词及覆盖请求，用响应条目、命中计数、下游调用和曝光逐一对照。浏览器核对推荐页、混排及用户 360。留存脱敏样本、耗时和资源对比，不以一次 200 或空列表验收。
4. 错误命中、超发、曝光错位均要求零例。若出现任一例或超过既有延迟与容量预算，停止放量。优先通过关闭结果缓存并按配置加载方式重启受影响实例旁路，验证命中停止及回源容量。若必须恢复原镜像，原缺陷也会恢复，先限制受影响入口，明确记录风险。不要清理整个 Redis。确认 C3 稳定后再进入 P3。
