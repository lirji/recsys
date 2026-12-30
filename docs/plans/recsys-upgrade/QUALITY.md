# 质量、一致性与调度设计 · 24～33

[实施顺序](PLAN.md) · [接口与数据约定](CONTRACTS.md) · [界面](CONSOLE.md) · [验证手册](VERIFICATION.md)

本章按业务效果拆分。07 先解决命中后重复，31 再降低反复重算成本。16 处理行为服务的可靠事实，30 处理引擎返回列表时的旧曝光交接，正式可见曝光另见 [来源契约](CONTRACTS.md#exposure)。

<a id="item-24"></a>

## 24 近期种子排序

**落点。** [RecallInputMapper.xml](../../../recsys-recall/src/main/resources/mapper/recall/primary/RecallInputMapper.xml)、`RecentPositiveItemsSource.java`、`MultiChannelRecallService.java` 和 `RecallInputsPostgresTest.java`。旧实现明确按 item_id 倒序，属于需要版本化的语义调整。

**流程。** 新查询先按 25 的有效事件筛选，再对 user_id、item_id 去重，以最近有效时间倒序、item_id 倒序稳定取前 N。相同物品多个事件取最新有效时间，处理空时间与迟到。一次取最大 seed 数，I2I、Swing、GENERATIVE 各取前缀。按实际执行计划评估 (user_id, ts DESC, item_id) 的部分索引，避免改变既有训练序列的时间方向。用独立策略版本做影子差集比较。

**验收与回退。** 给定较新小 ID、较旧大 ID、同刻、重复及低评分，核对每个前缀与独立计算相同。比较种子命中、候选贡献、PG 扫描和 P99；保留旧 ID 排序断言用于兼容分支，回退切旧版本并隔离缓存。

<a id="item-25"></a>

## 25 统一反馈语义

**落点。** `ActionType.java`、`PositiveFeedbackFilter.java`、`PositiveFeedbackMapper.xml`、`EngineBehaviorMapper.xml`、召回 Mapper、流式 `FeatureWindows.java` 和 Python 样本生成。新增 `contracts/feedback-v2.json` 作为版本化规则和跨实现固定样本。

**流程。** 建议以曝光仅作分母，CLICK 是经校验的点击，LIKE 是偏好，PLAY 需明确有效播放阈值，RATING≥4 是评分正例，低评分保留为已交互但不加兴趣。评分统计保留合法全量评分。将“已交互”“兴趣种子”“点击标签”“训练目标”作为不同列，不能共用一个布尔量。阈值和播放单位由 Q2 确认。规则版本随索引、窗口、样本和报表冻结；变更重建新读模型，旧记录不改。

**验收与回退。** 3.9、4、空值、重复、负播放、迟到和无合法归因点击在 SQL、Java、Python、Flink 的同列结果一致。旧 Seen 与新规则双读对照后才切换，失败退旧版本整组。

<a id="item-26"></a>

## 26 CTR 口径分离

**落点。** [BehaviorService](../../../recsys-behavior/src/main/java/com/recsys/behavior/BehaviorService.java#L140)、[Grafana](../../../docker/monitoring/grafana/dashboards/recsys-online.json#L77)、`AbReportMapper.xml`、`AbReportJob.java` 与控制台 `ReportBasis.tsx`。

**流程。** 旧实时看板分子增加 `action="CLICK"` 筛选，LIKE、PLAY 单列互动次数，避免把时窗内事件速率比解释为同批用户转化。旧交付按返回物品计数，正式版按同范围、场景、来源、实验版本与曝光时间窗统计唯一可见曝光。分子只认该集合内窗口合法的去重 CLICK。零分母显示未知。历史口径保留版本，实时速率与冻结归因报表分栏，明确延迟水位。

**验收与回退。** 固定 4 个有效曝光、2 次同号点击、1 个 LIKE、1 个 PLAY 及 1 个不匹配点击，同源正式 CTR 应为 1/4。核对迟到前后和重算，旧看板可回原版本并显式标记旧口径。

<a id="item-27"></a>

## 27 调试请求隔离

**落点。** `RecommendController.java`、`RecommendOrchestrator.java`、`StrategyOverride.java`、`SearchAdsOrchestrator.java`、`FeedOrchestrator.java`、`ExposureLogger.java`，新增 `DebugDecisionController.java`；迁移 `StrategyLab.tsx`、`RecallLab.tsx` 和调试页 API。当前解释请求旁路缓存仍可记旧曝光。

**流程。** 新增受权 `POST /api/debug/decisions`，服务端按可信调用身份选择 DIAGNOSTIC，独立于旧公共 GET。提取仅计算路径，广告只调用无写入的候选、报价和混排函数。禁止曝光签发、Redis 归因、结果缓存写、行为上报、频控、预算、DCO/GD 计数、Uplift 入组与正式指标。只留隔离诊断指标与访问审计。旧带覆盖或解释请求在兼容期记旧诊断来源，正式导出只接受获准的正向来源清单，缺来源一律排除。

**验收与回退。** 两次对比、历史重开、故障重试、手输来源参数后核对正式表、Outbox、Redis 业务键和计数增量均为零。冒充调试不获得收费豁免。关闭新调试入口时不转发到旧有副作用 GET。

<a id="item-28"></a>

## 28 策略对比可信

**落点。** `RankRouter.rankWithEvidence`、`RecommendExplain.java`、`StrategyLab.tsx`、`ResultDiff.tsx`、新增 `ServingEvidence.tsx`。旧页面按所选策略命名两列，无法据此推断服务端行为。

**流程。** 排序对比一次冻结候选 ID 及顺序、特征、分组、场景、时间和随机种子，计算一次粗排，分别执行两侧后续路径。禁止影子额外执行和不受控特征重读。只允许白名单策略，返回每侧实际策略、摘要、原因、阶段耗时和排位差。召回路对比共用用户上下文，按不同候选集计算交并，不能标作同候选排序对照。复用历史批次只读投影。

**验收与回退。** 两侧回退规则、缺证据、批次不同、单侧超时都显示不可比较及原因，另一侧仍可读。正常样例核对交集、独有、位置变化和并列稳定性。仅作诊断，不给统计显著性。旧客户端缺字段显示未知，关比较入口。

<a id="item-29"></a>

## 29 广告与混排并发

**落点。** [FeedOrchestrator](../../../recsys-rec-engine/src/main/java/com/recsys/recengine/FeedOrchestrator.java)、[JdbcAdRecallService](../../../recsys-ad/src/main/java/com/recsys/ad/JdbcAdRecallService.java)、`GrpcAdServingGateway.java` 和相关配置。旧固定线程池加 join 缺少统一等待预算。

**流程。** 引擎混排和投放侧四路召回分设 Spring 托管执行器。线程、队列、每主体在途和每路配额显式有界。父任务不在子池中阻塞等待，提交前判剩余时长，拒绝和超时分开记。子任务超时取剩余预算、下游上限两者较小值，预留合并和响应时间。约束 JDBC 取连接/语句与 gRPC deadline，取消只停止等待，底层退出后才释放槽。业务上下文按提交捕获并恢复。仅纯候选允许迟到丢弃，旧含扣费调用先隔离，未决走回查。

**验收与回退。** 同时施加单用户热点、慢 SQL、广告服务断连、队列满和中断，正常用户自然结果不因纯广告失败丢失。记录峰值槽位与 DB 连接总量，停压后无遗留在途。先关广告扇出、保自然结果，不用无界池兜底。

<a id="item-30"></a>

## 30 旧曝光可靠交接

**落点。** `ExposureLogger.java`、`EngineBehaviorMapper.xml`、`NaturalDeliveryService.java`、行为侧 `NaturalReceiptService.java`。新增引擎主库 `db/legacy-delivery/V001__delivery_outbox.sql`、`LegacyDeliveryRelay.java` 与行为侧受控消费适配器。旧日志单线程异步写库存在进程退出缺口。

**30a 兼容路径。** 兼容域引入服务端批次 deliveryId，交付前同事务写入最小不可变快照和待发布记录，唯一 (scope, exposureId)，记录位置、场景、来源、实际策略引用。按来源独占旧写或新写。新路径 relay 按原事件号发送，接收端用 Inbox 与兼容投影同事务，提交后才确认。TTL 归因键可重建，快速点击遇投影未到先核对交付权威或暂存待关联。新模式写入失败返回可诊断的未交付，禁止仍标成功。旧 GET 无稳定请求号的再次调用是新批次，不能承诺网络重试幂等。正式回执另走独立协议。

**30b 受权自然交付。** 在 15 前先打通与旧交付隔离的自然推荐、展示、点击和回查流程。引擎新增 `PersonalDeliveryController.java`、`VerifiedNaturalDeliveryService.java` 和 `db/personal-delivery/V001__personal_delivery.sql`，行为端新增 `PersonalReceiptController.java`、`VerifiedReceiptService.java` 与 `db/personal-receipt/V001__personal_receipt.sql`。14 建立 issuer、组织、主体到内部用户的受控唯一映射。网关和两端复核范围、发布来源、策略版本与操作绑定。按 [本人接口](CONTRACTS.md#personal) 先支持 FEED 的 PUT/GET 交付与 VISIBLE、CLICK 回执，新增 `console/src/pages/me/PersonalFeed.tsx` 的受限试点入口与有界回执适配。34 再补偏好界面与过滤，未开放前本入口限已批准的试点客户端。隔离账号一律标合成来源。

引擎只调用无旧埋点的候选计算，携带实际排序证据，持久提交最终交付后返回测量策略版本和有时限的回执引用。行为服务凭受信内部接口按该引用只读核对不可变交付、身份、内容、资格和原测量策略版本。核对失败不得接受为可见。有效回执、原号结果和待发事件同事务，点击等待合法可见依据；映射至已看时按稳定引用只生成一份有效行为和 LIVE 义务。单独保存正式导出的来源关系，隔离与试点运行不能共用来源。停新交付时按原时限继续受理已签发且仍获准的回执，撤权立即拒绝。该子步不接广告、不依赖 34 的偏好能力。

**验收与回退。** 提交前崩溃不产生可见资格，提交后未发送、投影后丢确认、Redis 故障和早到点击均可续办。新版本发布后旧资格仍按原策略核验，伪造版本、过期或跨主体引用不增加有效事件。旧交付永不直接构成真实可见分母。封新写后先按来源排空，核对事件与投影差额再撤换读取方。

<a id="item-31"></a>

## 31 智能失效与热点保护

**落点。** `RedisKeys.java`、`RecCache.Scope / Envelope`、`SeenProjectionService.java`、`SeenItemsSource.java` 和 `RecCacheRedisTest.java`。保留 v2 键，新增独立 v3 空间。

**流程。** 授权范围、用户、场景、有效 size、配置版本、向量/特征代、反馈代和偏好代共同构成缓存范围。DB 模式在接受事务推进版本，副本模式将有效事件去重和版本推进与 Seen 投影原子执行。仅有效状态变化递增，重放不变。读前冻结版本，版本未知旁路，迟到请求只能回写原代。优先缓存候选，命中后执行 07 与硬限制。按活跃度配置有上下限的 TTL 和抖动。同范围相同候选计算可合并，等待有界，每个新交付单独签发。

**验收与回退。** 两线程锁存模拟点击后旧写、版本回退、热点失效、跨场景与跨代访问。验证旧代不可命中，不同交付 ID 不合并。回退先关 v3，旁路存量 v2 直至旧 TTL 耗尽，再恢复兼容读。

<a id="item-32"></a>

## 32 持久离线调度

**落点。** [DagJob](../../../recsys-offline/src/main/java/com/recsys/offline/DagJob.java)、`Dag.java`、`JobRunner.java`，新增 `JobRunService.java`、`OfflineJobHandler.java`、`db/jobs/V001__job_run.sql`。控制台只访问运行投影或受限命令，不执行命令行字符串。

**流程。** 由 XXL-JOB 触发白名单计划，CLI 共用同一准入。持久化 run、step、attempt、分区检查点、输入摘要、租约和 fence，唯一 (scope,pipeline,businessWindow,inputDigest,revision)。重发复用原运行，明确重算才增 revision。先 dry-run 展开依赖，禁止定时隐式重跑具有清场副作用的 import；以已冻结数据集满足前置。短事务领取、分批处理、输出校验后发布，旧持有者不得提交。失败跳过下游，人工续跑从最后已提交分区开始。取消只阻断未来步骤。

**验收与回退。** 同时启动两个执行器只有一个有效发布，模拟租约过期、进程退出、上游部分写与撤销。调度成功仅在业务完成或明确可靠交接后报告，页面区分受理与完成。停触发后排空持久任务，手工 CLI 也需同一运行账。

<a id="item-33"></a>

## 33 质量检查与告警

**落点。** `DataQualityJob.java`、`DataQuality.java`、`DataQualityCoverageMapper.xml`、`DataQualityCheck.java`、`DiagnosisController.java` 和已有报表页。保留 ECE、PSI 和 embedding 检查，追加实际执行数据。

**流程。** 按快照统计非默认特征覆盖、有效索引覆盖、特征年龄、版本匹配率、各路准时返回及独有贡献、策略实际采用和回退。每项保存来源、时间、分子分母、期望方向、阈值版本、状态和影响的策略。分母空为 NO_DATA，来源异常为 UNKNOWN，过期为 STALE。必需项缺失或过期不允许晋级，可选项只停对应能力。增量输入和删除墓碑都校验。

**验收与回退。** 注入全零特征、空分区、旧水位、部分节点未装载及异常基线，检查告警去重、恢复和新旧报表兼容。回退阈值要追加策略版本，保留原始异常，不关闭必需项校验。

<a id="integrated-checks"></a>

## 实施与复验 · 2026-12-29

### 反馈、冷启动和缓存

- 旧行为仍为默认。在线服务使用 recsys.feedback.policy=v2。离线 ItemCF、UserCF、Swing、Bandit、FTRL 和用户向量任务使用 --feedback-policy=v2，冲突的 --min-rating 不接受。可靠实时任务使用 RT_FEEDBACK_POLICY=v2 或同名 CLI 选项，变更口径使用新窗口与独立状态。既有离线任务输出位置未变，只在隔离环境重建。
- [固定样例](../../../contracts/feedback-v2.json)覆盖曝光、播放、点击、喜欢和评分边界。v2 兴趣权重为点击 1、喜欢 2、4 至 5 星按原值。播放阈值未定，播放和低分仍计入已交互。近期种子按最新有效时间降序，同刻按物品号降序。此口径未替代归因标签或所有 Python 训练任务。
- 旧缓存命中重新检查已看集合，发现重合则重算整页。开启 v2 反馈或固定特征版本会旁路旧结果缓存。可选 recsys.cache.snapshot-namespace 仅限独占范围，绑定租户、向量代、偏好代及来源变更时应换值。v3 路径把真实已看集合排序后计算摘要，缓存键还包含用户、场景、条数、配置、反馈策略和特征代。超过一万条、异常、脏成员或未开启已看时旁路。TTL 随机缩短至多五分之一。旧请求只能写回原快照。每次命中仍需读集合，未实现事务内维护的单调代号和全链路热点合并。
- 已看过滤保留既有故障放行、全看完时的兜底。该行为不提供偏好硬屏蔽保证。回退时清空新命名空间配置，恢复原反馈与特征组合。旧键会按原 TTL 失效。

### 隔离排序对比

1. 独立联调栈固定同一测试目录、特征与模型。网关、引擎均开启鉴权并使用受控内部凭据，配置 recsys.integration.scope 与特征范围一致。权限服务按 ResourceAccess.objectId 对 observation 对象 rank-decision/加测试用户号授权 view。管理员仍需网关签发的 edge 身份和每次强一致判权。不开放新的授权关系。
2. [可选 Compose 配置](../../../docker/compose.debug-decisions.yml)传入 DEBUG_TEST_USER、FEATURE_RELEASE，按需叠加 compose.rank-bundle.yml。单独构建控制台设置 VITE_DEBUG_DECISIONS_ENABLED=true。引擎设置 recsys.debug.decisions.enabled=true、recsys.debug.decisions.test-user、recsys.feature.release、recsys.feedback.policy=v2。缺少鉴权或身份时关闭访问。
3. /strategy-lab 使用 POST /api/debug/decisions，请求体仅为 2～100 个不重复正整数构成的数组。比较的是给定候选的规则和 ONNX 排序，单次读取物品、用户和物品特征。模型未就绪仍显示规则，缺输入不对比，接口失败不尝试 GET。没有召回、粗排、曝光、竞价和实验分桶。浏览器验证用拦截响应，另有独立服务判权、真实推理测试。尚未完成真实组织跨服务测试、其他算法、历史回看和诊断审计。
4. 回退时先关闭服务侧诊断入口，前端保留隔离构建以禁止误发旧 GET。恢复旧构建会重新启用原有两次独立请求的页面，旧请求可能记录曝光。

### 监控与混排

- Grafana 仅计 action=CLICK 的点击速率，交付分母为零不出值，按排序和召回分别展示。正式实验需另行冻结可见曝光及去重归因。
- 广告关键词、语义、定向和热门各一条执行线程，分别允许两条排队。各通道每个实名用户仅允许一个在途请求。recsys.ad.recall.timeout-ms 默认 1000，配置范围 1～10000，属于隔离工程默认值。超过时间的纯候选不参与合并。混排广告限制四个执行线程且不排队，拥塞时走自然结果。已提交的旧广告调用可能产生资金副作用，仍等待其完成。尚未证明下游 JDBC 时限、真实混合流量、未决回查和端到端时延目标。

<a id="dag-lease"></a>

## 现有 DAG 执行器的租约保护

`DagJob` 每次执行使用独立持有者标识，每个步骤前核验并延续 6 小时租约。在项目单机 Redis 内用 Lua 分别原子完成条件续租、条件写入七天状态和条件释放。锁到期后，旧持有者无法删除新锁、覆盖状态或再启动下游。兼容原有键名和状态编码。部署时应先排空旧版本的执行器，旧代码会无条件删除同名锁。跨槽 Redis Cluster 不在该脚本支持范围。

`DagJobRedisTest` 在第一个业务步骤中模拟其他运行接管，校验新锁和两个步骤的状态保留，旧运行停止。超过租期的在途业务写入仍需各输出端实行版本核验。以上不提供持久运行账、分区恢复或 XXL-JOB 调度。禁止据此自动重跑会清场的导入。

<a id="frozen-feedback"></a>

## 同一批次的点击归因与 Bandit · 2026-12-30

[冻结回执契约](../../../recsys-offline/src/main/java/com/recsys/offline/FrozenFeedback.java) 使用 UTC 毫秒。只接收范围、场景、实验版本、资格政策和来源确定的快照。可见记录必须在资格有效期内，点击按唯一事件号和曝光号两层去重，核对主体、物品、来源、臂和左闭右开的窗口。重复号异义直接拒绝。只有窗口成熟、来源无洞且唯一曝光量相符时才输出可见 CTR，零分母保留空值。旧的交付分母、互动速率不变。

- `ab-evidence` 可以使用 `--observations=<绝对路径> --observations-sha256=<外部固定摘要>`，不能同时传旧 snapshot、sha256。模式 SANDBOX 始终为诊断。正式来源 VERIFIED_VISIBLE 另须由受控作业环境通过 RECSYS_VERIFIED_OBSERVATIONS_SHA256 固定同一摘要。该检查不能替代来源审核和采集授权。报表保留原五列及分臂统计，追加 basis、window_state、unique_visible、unique_clicked、visible_ctr、排除和重放计数，未授予业务收益结论。
- `dataset-features --indexes=cf-idf` 可选用相同的两个 observations 参数一起发布 Bandit。v4 清单追加观测数、来源快照及模型摘要。只用交付时已有的五维快照，要求曝光与特征一一对应、水位在训练截点内、同时存在正负例。核验时传入相同文件与摘要，读端核对实际载荷摘要和顺序。v2、v3 不混入其他日期的旧 Bandit 键。
- [固定真值](../../../recsys-offline/src/test/java/com/recsys/offline/FrozenFeedbackTest.java) 中 4 个可见曝光、1 次有效点击及重投、LIKE、PLAY、错误主体和窗口右边界点击得到 1/4。模型累计 4 次观测、仅 1 次奖励。无水位、空分母、晚到特征、异义回执和未批准的正式来源均不能进入训练。经独占 PostgreSQL 与 Redis 验证发布、只读审计及损坏拒绝。未从 MovieLens 评分虚构曝光，也未开通真实采集。

<a id="jobs-audit"></a>

## 发布巡检的调度与质量账 · 2026-12-30

[运行账](../../../recsys-offline/src/main/resources/db/jobs/V001__job_run.sql)在独立的 PostgreSQL 库中按 jobs 目录的 V001、V002、V003 顺序安装。只在新库执行一次。执行器持有 jobs_v1 和 jobs_api_v1，按 JOBS_SCOPE 隔离。控制台另设账号，仅授 jobs_api_v1 的 USAGE，plans、runs、steps、attempts、metrics、job_command 的 SELECT，job_command 的八列和 job_access 的四列 INSERT。列名和负向权限用例见 [JobConsolePostgresTest](../../../recsys-console/src/test/java/com/recsys/console/jobs/JobConsolePostgresTest.java)。不授 UPDATE、DELETE 或底表权限。数据库角色和网络边界由环境提供。生产环境禁止不同租户共用有全域视图读取权的连接。

**生成和执行。** 固定 DATASET_JDBC_URL、DATASET_DB_USER、DATASET_DB_PASSWORD 和 DATASET_REDIS_HOST、DATASET_REDIS_PORT，对应受权的只读数据源。执行器另设 JOBS_JDBC_URL、JOBS_DB_USER、JOBS_DB_PASSWORD、JOBS_SCOPE、JOBS_PLAN_DIR。计划目录仅供登记人写入，执行器只读。登记不等于本人预检。只传文件引用和摘要，禁止将凭据放入参数、日志或计划。

```sh
pin=$(python3 -B scripts/prepare_release_audit.py --target "$TARGET" --scope "$JOBS_SCOPE" \
  --window "$CUTOFF_SECONDS" --feature-release "$FEATURE_RELEASE" --feature-manifest "$FEATURE_MANIFEST" \
  --rank-sha256 "$RANK_SHA" --vector-version "$VECTOR_VERSION" --recall-version "$RECALL_VERSION" \
  --runtime "$SNAPSHOT" --output "$JOBS_PLAN_DIR")
java -jar "$OFFLINE_JAR" --job=release-audit --action=VALIDATE --plan-sha256="$pin"
java -jar "$OFFLINE_JAR" --job=release-audit --action=REGISTER --plan-sha256="$pin"
java -jar "$OFFLINE_JAR" --job=release-audit --action=DRAIN
java -jar "$OFFLINE_JAR" --job=release-audit --action=CONTROL
```

由可信运维人员通过 CLI 指定 RUN，或由控制台申请后执行 DRAIN。RESUME 和 CANCEL 必须指定原计划及运行当前的 expected-version。重放只认原计划、步骤和检查点。接管提高 fence，旧持有者不能修改进度或发布结果。触发中断时先查原号和运行尝试。命令租约超时后优先对账已发生的尝试，不自动重算。取消在独立的 CONTROL 通道执行，不承诺撤销已提交分区。

**调度。** 仅独立的 release-worker 进程加载 XXL-JOB。配置 XXL_JOB_ADMIN、XXL_JOB_ACCESS_TOKEN、XXL_JOB_APP、XXL_JOB_IP、XXL_JOB_PORT、XXL_JOB_LOG_DIR，限制调度网络到可信管理端。recsysReleaseAudit 只接收计划摘要。recsysJobCommands、recsysJobControl、recsysQualityExpiry 都使用空参数，每次分别处理至多一条命令、一条取消或执行过期检查。回滚先停新命令，再处理存量和到期回收，核对租约后停执行器，保留只读查询和审计记录。

**控制台接口。** 显式打开 RECSYS_CONSOLE_JOBS_ENABLED，配置 CONSOLE_JOBS_JDBC_URL、CONSOLE_JOBS_DB_USER、CONSOLE_JOBS_DB_PASSWORD。写另开 RECSYS_CONSOLE_JOBS_COMMANDS。管理员须在同一组织拥有 pipeline / RELEASE_AUDIT 的 view 和相应动作权。GET /api/console 下的 job-plans、jobs、job-commands 按创建截止时间和当前状态查询。随机游标在 Redis 绑定操作者、范围和条件，五分钟过期后须重新取首批。jobs/{id} 返回检查点、最近 100 次尝试和质量明细。job-access 返回获准动作。PUT job-commands/{id} 按原号和意图去重，运行前核对本人同一计划预检成功。编号冲突或版本过期返回 409。受理或执行中返回 202，GET 同路径回查，列表只含本人命令。PAUSED 需要核实原因和续办条件。操作成功和质量通过分开判断。

**质量口径。** release-v1 明确记录来源、分子、分母、阈值、方向、观测时间和有效期。基础项 ALL 与分路准入分别计算，零分母、缺证据、过期均不能通过。当前门槛随数据库时间变化，最迟 900 秒失效，历史判定保留。告警按来源、策略和指标去重，恢复单独记账。GET /api/console/readiness 的 execution 来自应答实例最近五个自然分钟的实际请求，剔除探针，不能推断全批次流量。历史查询不返回实时计数。

**隔离复验。** 本地同一组 MovieLens、Redis、ONNX 和向量版本，首次巡检 49 项中 18 项通过、31 项无样本。两实例加载相同版本，固定候选对 20 次实际请求均采用 ONNX，U2U 和 HOT 各 20 次按预算返回，分别累计 1,000 个候选、572 个独有候选。加入窗口后 25 项通过，恢复 7 项，24 项仍无样本。真实离线包用原命令排空一次产生一次运行，再次排空返回 EMPTY。仅回环网络验证 XXL-JOB 注册、错误回调与注销。独立 SpiceDB 验证跨域拒绝和撤权。现有旧 DAG 继续使用原租约保护，尚未全部迁入新账。以上不能证明生产注册、真实流量或正式告警外送。

<a id="personal-receipts"></a>

## 30b、34、36 本人交付与测量

在 [本人域授权](PRODUCT.md#personal-principal) 完成后，为引擎主库单独应用 `db/personal-delivery/V001__personal_delivery.sql`，行为端在已执行可靠行为迁移的独占库上应用 `db/personal-receipt/V001__personal_receipt.sql`。应用账号只读政策和内容许可。运行时不会凭空生成许可，也不会创建表。仅启用个人试点的行为实例禁用普通行为录入，原服务继续承接老入口。

|控制点|使用方式|
|---|---|
|引擎交付|`RECSYS_PERSONAL_ADMISSION=true`。按 scope、来源引用、审批号和版本登记政策、内容范围，隔离来源使用 ISOLATED。文本基准 natural-text-v1 要求连续可见至少 1000 ms，最低比例 5000 万分点，有效期 300000 ms。查询还要求 allow_search|
|行为受理|`RECSYS_PERSONAL_ENGINE_URL` 指定内部引擎根地址。打开可靠捕获和 `RECSYS_PERSONAL_RECEIPTS`，仅允许行为服务用短期 SERVICE 凭据请求 `/internal/personal/verify`。两端 `RECSYS_PERSONAL_VERIFIED` 默认关闭，正式来源必须使用独立部署和独立授权|
|消息|为每个范围准备独占的 Kafka 主题，后缀为 `.me-ISOLATED-<scope>` 或 `.me-VERIFIED_VISIBLE-<scope>`。点击使用 `behavior-accepted-v1` 加后缀，分别配置行为的 events.topic、events.relay-enabled 和引擎的 seen.live-topic、独占消费组及恢复基线。自然可见和会话使用 `personal-visible-v1`、`personal-session-v1` 加相同后缀，由 `RECSYS_PERSONAL_RELAY` 控制。仅向预置主题授权，不开放任意建主题|
|停用|先停止签发，原资格按原政策核验至到期。紧急撤销直接拒绝，停止受理后仍可排空队列。待发按原事件号接管，20 秒租约、最多 8 次，耗尽进入 PAUSED，按事件号与代理记录核对后受控处置。不可把未决发送改记为成功|

`PUT /api/me/deliveries/{命令 UUID}` 支持 FEED 和获准的 SEARCH。初始登记冻结实验和政策版本，计算前后检查授权，最后整批写入物品快照、原位置、可见资格、实际排序和白名单理由。命令同号异义返回 409，处理中 202，PAUSED 可按原号、原参数续办。命令查询和理由重开会重读授权、内容摘要和屏蔽，永不补写历史。理由只从当次实际进入候选的 HOT、VECTOR、SEMANTIC 通道生成，无法证明时隐藏。

`PUT /api/me/receipts/{命令 UUID}` 必须带原始 receiptRef、exposureId 和 policyVersion。VISIBLE 另带 minRatioBps、durationMs、visible、focused，CLICK 不收计时字段。后台、焦点丢失、过短及超过签发时长的报告均不能产生有效事实。点击可先到，等待期间返回 202；早到点击与可见按曝光锁串行，最终行为时间取首次点击的数据库受理时间。测量命令、可见事件、行为及可靠 LIVE 义务同库原子提交。命令号、事件号、曝光号和行为号用途不同，不能单凭请求成功计数。

`PersonalDeliveryPostgresTest`、`NaturalCandidatesTest` 覆盖原号并发、第二位置失败回滚、政策切换、权限变化、已看恢复和屏蔽。 `VerifiedReceiptPostgresTest` 和 `EngineProofClientTest` 覆盖先点击、丢响应、并发重复、证据修改、撤权、最终确认失败和 HTTP 绑定。测量只能核对客户端按政策上报的证据，无法证明人眼注视。正式流量审批、用户研究与独立联调需另核。


`PersonalChainIntegrationTest` 在独占 PostgreSQL、Kafka 和 Redis 中检查了一个合格可见、一个点击、一个逻辑事件。跨目标主题的发送全部失败。正确的 LIVE 主题在分区 0 收到两份同字节消息，消费组提交偏移量 2，数据库记两次物理应用，Redis 已看集合只有一个物品。重开消费者后集合相同。此用例直接注入隔离交付资格，浏览器和正式来源另验。

<a id="legacy-outbox"></a>

## 旧交付持久化与归因 · 2026-12-30

30a 保留原 GET 调用及曝光 ID 字符串契约，每次请求独立签发。旧模式仍使用 UUID。受控迁移模式使用 `ld1.<scope>.<uuid>` 保留空间，前端将整个值原样回传。每批保存服务端交付号、固定事件号、接收库来源号、分桶、场景、数据库时间、位置、实际评分路径和可核对的消息摘要。没有可见、个人训练或计费资格。

1. 只在获准的独占来源迁移。行为端先完成可靠行为迁移及 `db/rank-evidence/V001__rank_evidence.sql`，执行行为包的 `db/legacy-delivery/V001__delivery_inbox.sql`。引擎单独执行 `db/legacy-delivery/V001__delivery_outbox.sql`。不能同时启用个人试点。两端在各自 `binding` 中登记相同 `scope`、实际 `behavior_event_source.source_id` 和批准依据，默认未激活。停旧来源、排空异步写后再激活，接收端触发器会拒绝未登记的曝光。
2. 两端启用安全链、非默认内部密钥、同一 `recsys.integration.scope` 和 `recsys.legacy-delivery.enabled`。行为端需 `recsys.behavior.events.capture-enabled` 及 `recsys.legacy-delivery.engine-url`。引擎配置 `recsys.legacy-delivery.behavior-url`，分别开启 `recsys.legacy-delivery.relay` 和 `recsys.legacy-delivery.capture`。所有新开关默认关闭。内部地址只含服务根地址，服务间校验独立角色。网关无内部路由。
3. 返回前在同一事务冻结整批、所有曝光与发送义务。提交失败返回 503，拒绝旧异步补写。可靠模式为记录实际打分旁路旧候选缓存。行为端把 Inbox、曝光、兼容明细和实际打分证据一次提交，按事件号、批次及摘要去重。快速点击先查接收库，再通过签名 HTTP 回查权威。分桶和场景来自交付，精确 Redis 键最多恢复至原期限。
4. 发送租约 15 秒，领取代单调递增。超时按同号重试，最多八次，错配确认和无效消息进入暂停。复核时查看 `legacy_delivery_v1.outbox` 的状态、原因、到期时间和 fence，按原事件号及当前 fence 恢复。排空时停新签发、保留回查与发送器，核对全部原事件投影完成才可切回旧写。切换后保留受权的历史回查能力和原始记录，禁止抹除未确认义务。

**隔离验证。** `LegacyDeliveryIntegrationTest` 用两套独立 PostgreSQL、回环 HTTP 和服务签名校验。六个并发发送者重放同一批，收件投影只产生一次。先点击后投影、应答丢失、单条物品约束导致整批事务失败、陈旧发送者、八次失败、暂停恢复和异号重放均按原记录核对。兼容端以同一份签发记录恢复授权，不依赖连上共享环境。

<a id="feedback-generation"></a>

## 07、31　点击生效和并发回源

**开关和数据。** 旧键 v2 与原 v3 全集摘要保持可用。只开 `recsys.cache.candidate-checks=true` 时，命中一次只核对页内 ID。PG 用一次 EXISTS，Redis 用一次 SMISMEMBER。命中已看项时整页重算，沿用全看完回退。硬屏蔽、本人偏好与实际模型证据交付各走独立路径，不复用普通结果。曝光和重复事件不算新的已看物品。

开启 `recsys.cache.feedback-generations=true` 还需要独立的 `recsys.integration.scope`、`recsys.cache.snapshot-namespace` 和已看过滤。每个来源用自己的库或 Redis 实例。先完成下列准备，再让所有读写者同步切换。

- 直读模式在行为所有者的维护窗口一次执行 [V001](../../../recsys-behavior/src/main/resources/db/feedback/V001__seen_generation.sql)。事务内锁表、装入存量引用数并建立触发器。插入第一条正反馈或删除最后一个引用才能改变代号，移动物品同时修正两侧，回滚一起撤销。清表换纪元。引擎只读当前来源与用户版本。
- 副本模式使用原集合和同槽元数据。一次 Lua 写同时记录首次纪元、版本、基数与变更时刻。重投不累加。未初始化、错误类型、集合丢失、基数漂移或元数据损坏均不能复用结果。先补齐消费和校验缺口，再换命名空间恢复。禁止在同一份投影混跑旧写入器，禁止只恢复元数据或在原命名空间回灌历史快照。

**请求。** 原请求维度与实验、策略、特征、向量、召回、反馈版本在读前固定。旧请求回填仍然使用原键。活跃五分钟内 TTL 上限取默认上限与 `active-ttl-seconds`（默认 30 秒）的较小值，v3 再向下抖动至多两成。单实例最多 128 个在算范围，每范围至多 32 个等待者，`coalesce-wait-ms` 默认 400 毫秒。只共享未签发候选，等待者重新核对代号，换代、等待超时、占位耗尽或计算异常返回 503。来源未知旁路并计数，显式 `strict-freshness=true` 时拒绝。回退先关闭读写缓存，等原 v2 TTL 上限耗尽并确认投影完整，再切回原读法。保留版本表供对账。

**复验。** `FeedbackGenerationTest` 覆盖实库并发、撤销、迁移、截断和事务失败。引擎的 `EngineInputsPostgresTest`、`RecommendIntegrationTest`、`RecCacheRedisTest` 和 `CandidateFlightsTest` 分别核对实际读取、首次与半程命中、临期、失效、旧写、并发、容量及异常清理。一次隔离运行中，DB 点击提交后首个满页更新约 22 毫秒，Redis 已看写入后观察到新版本约 2.7 毫秒。固定四项候选，8 个同时请求计算 1 次并签发 24 个不同曝光号，点击后下一页补满 3 项，重复点击不再触发计算。以上只衡量本地可读以后的结果，未计入用户上报、排队或消费积压时间，不能作为 Q2 正式承诺。

<a id="golden"></a>

### 32、33、47 黄金样本巡检

RELEASE_AUDIT 的 schemaVersion=1 兼容原文件和运行键。版本 2 追加 paritySha，指向同一受控目录中按原文 SHA-256 命名的 JSON 文件，限 64 KiB。文件按 FeatureParityJob.Golden 绑定 scope、datasetId、featureRelease、featureSha、schema 和 samples。样本只用独占合成输入，按字段提供修订、决策毫秒、删除高水位和在线值及缺失标记，禁止携带主体信息。决策时刻不晚于计划的秒级截点。预检与登记均拒绝不匹配，实际 FEATURES 步骤重新读取并核验原文件，只有原 Redis 全量核对与黄金样本同时通过，PARITY/ALL 才通过。运行账只记录计数，续跑沿用原检查点。若要更换样本，重新签入计划并增加修订。该检查不改变遗留作业的写入或发布权限。

<a id="recall-decision"></a>

### 27、28 固定种子召回对照

在上述隔离构建启用 recsys.debug.decisions.recall，或使用 compose.debug-decisions.yml。仅对 observation 的 recall-decision/测试用户号授予 view。浏览器入口由 VITE_DEBUG_DECISIONS_ENABLED=true 或 recall-decision 打开，仅管理员主动触发 POST /api/debug/decisions?mode=recall，不接收正文或其他参数。服务端从已绑定 v3/v4 清单读取一次近期正反馈，复用 ItemCF 与 Swing 只读倒排，各取最多 100 个候选，同分按物品号升序。两路共享一秒执行窗口，超时或繁忙保留另一路，不能解释为零贡献。提交前后均核对清单及权限。无交付、缓存写、选组和收费。未覆盖所有召回路与广告混排，不开放旧诊断回退。
