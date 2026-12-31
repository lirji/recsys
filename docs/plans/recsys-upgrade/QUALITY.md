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

**检查点重放。** 特征年龄按秒计，分母必须为 1，缺测的 0/0 保留为 NO_DATA。采用和回退的分母必须相同，两项分子之和必须等于请求总数。分母或计数矛盾记为 UNKNOWN，异常年龄阻止基础放行，排序计数异常只限制 ONNX。原阈值不变。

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

**消费积压时的短期过滤。** 仅在行为服务与引擎使用同一独占 Redis、同一数据范围时，为两端设置相同的 `recsys.behavior.recent-click-scope`（1～48 位英文字母、数字、下划线或连字符）。默认空值关闭。行为服务需要启用可靠事件捕获与 LIVE 投递，引擎使用 `seen-source=replica` 且开启已看过滤。先上线支持该配置的两端，再启用读端和写端。只对启用后经普通行为接口首次提交且曝光归因通过的 CLICK 生效。个人回执、直读库和历史导入沿用原路径。

行为服务在事务提交后、HTTP 应答前写独立有序集合，按范围和用户分开。Redis 时钟计时，最多保留最近 5 分钟内的 128 个不同物品。重试、碰撞、回滚和纯曝光不续期。写失败计入 `recsys.behavior.recent_click.failures`，已提交点击仍交给 LIVE 消费。提示不修改已看集合、反馈代或位点。普通推荐将提示纳入候选缓存与并发合并的键，过滤后重排补位。签发前发现新增提示时拒绝旧结果，返回 503。读取异常按原反馈策略处理，严格模式拒绝，兼容模式旁路缓存。提示缺失、过期、超出容量、写失败或仍未提交时无法保证消费前去重，全部候选均已看时，若去重后仍有足够的其他物品填满请求页，兜底排除近期点击。否则保留原候选，避免仅有一件时返回空页。仅非空点击提示使用 recent-click/v2 缓存键，避免复用旧策略页面。

回退时清空两端的该项配置并重新加载，保留可靠投递和正式副本，临时键自行过期。若有积压，停用后可能再次看到未投影的点击。隔离复验使用 `scripts/check_local_serving.py --delayed-feedback`，消费启动前清除本次测试提示，确认最终过滤独立来自 LIVE 副本。

**开关和数据。** 旧键 v2 与原 v3 全集摘要保持可用。只开 `recsys.cache.candidate-checks=true` 时，命中一次只核对页内 ID。PG 用一次 EXISTS，Redis 用一次 SMISMEMBER。命中已看项时整页重算，沿用全看完回退。硬屏蔽、本人偏好与实际模型证据交付各走独立路径，不复用普通结果。曝光和重复事件不算新的已看物品。

开启 `recsys.cache.feedback-generations=true` 还需要独立的 `recsys.integration.scope`、`recsys.cache.snapshot-namespace` 和已看过滤。每个来源用自己的库或 Redis 实例。先完成下列准备，再让所有读写者同步切换。

- 直读模式在行为所有者的维护窗口一次执行 [V001](../../../recsys-behavior/src/main/resources/db/feedback/V001__seen_generation.sql)。事务内锁表、装入存量引用数并建立触发器。插入第一条正反馈或删除最后一个引用才能改变代号，移动物品同时修正两侧，回滚一起撤销。清表换纪元。引擎只读当前来源与用户版本。
- 副本模式使用原集合和同槽元数据。一次 Lua 写同时记录首次纪元、版本、基数与变更时刻。重投不累加。未初始化、错误类型、集合丢失、基数漂移或元数据损坏均不能复用结果。先补齐消费和校验缺口，再换命名空间恢复。禁止在同一份投影混跑旧写入器，禁止只恢复元数据或在原命名空间回灌历史快照。

**请求。** 原请求维度与实验、策略、特征、向量、召回、反馈版本在读前固定。旧请求回填仍然使用原键。活跃五分钟内 TTL 上限取默认上限与 `active-ttl-seconds`（默认 30 秒）的较小值，v3 再向下抖动至多两成。单实例最多 128 个在算范围，每范围至多 32 个等待者，`coalesce-wait-ms` 默认 400 毫秒。只共享未签发候选，首请求和缓存命中请求在签发前重新核对反馈代号，等待者也重新核对代号，换代、等待超时、占位耗尽或计算异常返回 503。来源未知旁路并计数，显式 `strict-freshness=true` 时拒绝。回退先关闭读写缓存，等原 v2 TTL 上限耗尽并确认投影完整，再切回原读法。保留版本表供对账。

**复验。** `FeedbackGenerationTest` 覆盖实库并发、撤销、迁移、截断和事务失败。引擎的 `EngineInputsPostgresTest`、`RecommendIntegrationTest`、`RecCacheRedisTest` 和 `CandidateFlightsTest` 分别核对实际读取、首次与半程命中、临期、失效、旧写、并发、容量及异常清理。一次隔离运行中，DB 点击提交后首个满页更新约 22 毫秒，Redis 已看写入后观察到新版本约 2.7 毫秒。固定四项候选，8 个同时请求计算 1 次并签发 24 个不同曝光号，点击后下一页补满 3 项，重复点击不再触发计算。以上只衡量本地可读以后的结果，未计入用户上报、排队或消费积压时间，不能作为 Q2 正式承诺。

<a id="golden"></a>

### 32、33、47 黄金样本巡检

RELEASE_AUDIT 的 schemaVersion=1 兼容原文件和运行键。版本 2 追加 paritySha，指向同一受控目录中按原文 SHA-256 命名的 JSON 文件，限 64 KiB。文件按 FeatureParityJob.Golden 绑定 scope、datasetId、featureRelease、featureSha、schema 和 samples。样本只用独占合成输入，按字段提供修订、决策毫秒、删除高水位和在线值及缺失标记，禁止携带主体信息。决策时刻不晚于计划的秒级截点。预检与登记均拒绝不匹配，实际 FEATURES 步骤重新读取并核验原文件，只有原 Redis 全量核对与黄金样本同时通过，PARITY/ALL 才通过。运行账只记录计数，续跑沿用原检查点。若要更换样本，重新签入计划并增加修订。该检查不改变遗留作业的写入或发布权限。

<a id="recall-decision"></a>

### 27、28 固定种子召回对照

在上述隔离构建启用 recsys.debug.decisions.recall，或使用 compose.debug-decisions.yml。仅对 observation 的 recall-decision/测试用户号授予 view。浏览器入口由 VITE_DEBUG_DECISIONS_ENABLED=true 或 recall-decision 打开，仅管理员主动触发 POST /api/debug/decisions?mode=recall，不接收正文或其他参数。服务端从已绑定 v3/v4 清单读取一次近期正反馈，复用 ItemCF 与 Swing 只读倒排，各取最多 100 个候选，同分按物品号升序。两路共享一秒执行窗口，超时或繁忙保留另一路，不能解释为零贡献。提交前后均核对清单及权限。无交付、缓存写、选组和收费。未覆盖所有召回路与广告混排，不开放旧诊断回退。

<a id="remaining-quality"></a>

## 第一批剩余设计 · 反馈、对照、负载与作业

[总计划与顺序](PLAN.md#batch-1) · [接口版本](CONTRACTS.md#batch-1-contracts) · [页面](CONSOLE.md#batch-1-ui) · [验收入口](VERIFICATION.md#batch-1-checks)

以下按 `90c17fa6` 区分现状和拟改动。各节的数值用于固定隔离试验或说明已有配置，正式阈值按 [Q1～Q8](DECISIONS.md) 另定。Java 文件名相对各自模块的 `src/main/java/com/recsys/`，同名 Mapper 的语句置于对应资源 XML。

<a id="remaining-25"></a>

### 25　从事件到训练输入的反馈契约

**起点。** [FeedbackPolicy](../../../recsys-common/src/main/java/com/recsys/common/constant/FeedbackPolicy.java) 和 [十个边界样例](../../../contracts/feedback-v2.json) 已将兴趣和已交互分开。[verify_contracts.py](../../../scripts/verify_contracts.py) 自己重算样例，训练器直接读 CSV。`GenSamplesMtJob` 把评分交互写成 `label_click`，`GenSamplesImprJob` 还把窗口内的多类互动当作点击，二者可写同名文件。只改 Python 列名无法恢复曝光归属。

**先做失败用例。** 以同一物品在相邻两个时刻的曝光、只有第二次的合格点击、一次低分、一次重复点击构造固件。证明从旧两列无法确定哪次曝光被点击。固定旧导出结果作回归，给新导出附带下列语义，不猜测历史标签。

|事件或条件|已交互|v2 兴趣权重|允许训练的目标|
|---|---|---|---|
|IMPRESSION|否|0|须另有合格可见回执才能作 26 分母|
|CLICK|是|1|只有 26 接受的点击才记可见点击正例|
|LIKE|是|2|偏好目标，不能推断收藏或点击|
|PLAY，包括负值或缺单位|是|0|不推断有效播放。37 只收独立、实测的进度区间|
|RATING|是|有限且 4≤值≤5 取原值，其余为 0|评分训练先校验来源的合法评分域，低分保留统计，空值和非法值不得入评分统计|
|未知动作、格式非法或同号异义|不生成训练行|无|拒绝这批，输出脱敏原因计数。完全相同事件号与内容只计一次|

**生成及消费顺序。**

1. 在 `recsys-offline` 增加 `FeedbackSampleManifest.java`，将 `GenSamplesJob`、`GenSamplesMtJob`、`GenSamplesImprJob` 的写出交给同一封装。原命令默认沿用旧行为。新增显式 `--sample-contract=v2`，必须同时选择 `--feedback-policy=v2`，冲突的 `--min-rating`、全量穿越模式及未经批准的播放阈值拒绝。封存数据集、目录、特征顺序和训练截点，按时间、事件号稳定排序，同时间先生成样本再应用交互。无事件号的静态评分只接受数据集绑定的稳定行号，不能跨数据集去重。用于兴趣的序列只收正权重，负采样排除截至该时刻的已交互集及当行物品，固定种子，候选耗尽计缺额，不用未来行为筛选。训练和验证按时间切，归因窗跨界丢弃计数。
2. 输出独立目录内的原列 CSV 与 `samples.manifest.json`。单目标 `RATING_PROXY` 表示高分与抽样未交互，双目标 `INTERACTION_PROXY` 中旧两列分别表示评分交互和高分，禁止对外称点击。`gen-samples-impr` 的旧归因只保留 `LEGACY_INTERACTION`，禁止作为 v2 可见标签。需要 `VISIBLE_CLICK` 时新增 `VisibleSampleExport` 从 `FrozenFeedback.trainingRows` 读取，只有五维和点击真值，缺少稀疏列或第二目标的训练器拒绝，不能用 0 补列。`ObjectiveSamplesJob` 保留独立掩码格式。
3. 清单固定 `schema=2,scope,datasetId,source,kind,policy,policySha,playThreshold=null,cutoffMs,splitAtMs,columns,denseOrder,sequenceOrder,seed,counts,csvSha,observationsSha?`。`counts` 按分区列行数、正负、剔除与重复数。时间 UTC 毫秒，旧秒输入检查溢出后转换。暂存文件关闭后验行数、列顺序与字节摘要，清单最后发布，外部计划固定清单摘要。新目录只建一次，失败目录不可消费，日志不写样本。后续播放策略须另起版本，明确单位、比较边界、去重方式和适用日期，对应 Java、SQL、Flink、Python 一起重建。
4. 新增 `train/feedback_contract.py` 的 `load_samples(path, manifest_sha, allowed_kinds, required_columns)`。限制在计划目录内的普通文件，拒绝重复键、未知版本、摘要不符、缺列、重复列、稀疏 ID 精度丢失、非有限数、乱序分区和非法二元标签。校验与解析使用同一份字节或只读快照。`scripts/verify_contracts.py` 直接调用该模块的纯规则函数，无需安装深度学习依赖。各训练器在任何拟合、词表学习或制品写入前调用，制品旁记录输入摘要、语义和规则版本，避免破坏严格解析的旧模型包。

|现有训练入口，均在 `recsys-offline/train`|新契约准入及检查|
|---|---|
|`train_lgbm.py`、`train_deepfm.py`、`train_dcn.py`、`train_two_tower.py`|`samples.csv` 只接 `RATING_PROXY`，按各自列集和五维或八维顺序校验，双塔额外绑定物品表，正例只取 `label=1` 且 split=train，只用训练行或截点前的目录生成物品和类目词表，不使用验证标签。需训练真实点击头时另用匹配的可见样本与模型版本|
|`train_mmoe.py`、`train_ple.py`、`train_din.py`、`train_dien.py`、`train_sim.py`|`samples_mt.csv` 只接 `INTERACTION_PROXY`，校验高分蕴含交互，序列物品、类目和长度对齐，SIM 复用 DIN 读入。保留旧模式但不得作正式 CTR|
|`train_mind.py`、`train_lightgcn.py`、`train_tiger.py`|统一传入文件与摘要，明确各自消费的正例列、序列截断及训练分区。MIND、LightGCN 继续限 `label_like=1` 且 split=train。TIGER 固定语义 ID 版本，保留原时间分区，禁止合并后再次随机切分|
|`train_objectives.py`、广告及检索训练|分别走 37、广告快照及配对语料契约。不强制它们改读上述 CSV|

**验收与回退。** 扩展 `PositiveFeedbackPostgresTest`、`FeatureWireTest`（解码正例）及 `FeatureWindows` 的窗口测试、新增 `test_feedback_contract.py`，逐行比对 SQL、Java、Flink、Python 各自负责的列及聚合。覆盖 3.9/4/5/6、空值、负播放、相同时间、晚到、跨窗、混用代理和真值、换文件不换摘要。每个训练入口至少一正一反，非法输入写出制品数为 0。保留旧分区和清单，回退整套策略、索引、窗口及训练制品，禁止用同一窗口状态切换语义。Q2 未决时 `playThreshold` 固定为空。

<a id="remaining-26"></a>

### 26　同批可见 CTR 的贯通验证

**现状与边界。** [FrozenFeedback](../../../recsys-offline/src/main/java/com/recsys/offline/FrozenFeedback.java) 已计算成熟度、去重和可见 CTR，[固定真值](#frozen-feedback) 已通过局部验证。剩余任务是证明统计、训练、实验读数和展示使用同一批次。保留 `BehaviorService` 与 Grafana 的事件速率、`AbReportJob` 的旧口径，避免再写一套归因逻辑。

1. **输入。** `AbEvidenceJob`、`VerifiedExperimentJob` 的 A/B 段、`DatasetFeaturesJob`、`ObjectiveSamplesJob` 和 25 共用同一份 A/B 观测文件及外部摘要。A/A 段使用独立授权的前序快照；两段曝光号不得重叠。核对 `scope,dataset,scene,source,policy,version,start,end,horizon,watermark,sourceAccepted` 和实验臂。范围、版本、资格或来源冲突拒绝混合，重算使用新摘要和修订，不覆盖历史。正式来源另核对既有环境摘要及批准，测试仅用 SANDBOX。
2. **不变量。** 有效资格满足 `issued ≤ visibleAt < expires`，分母为 `[start,end)` 内被接受且去重的合格曝光。点击按事件号去重，同曝光多次合格点击只取最早一次，时间为 `[visibleAt,visibleAt+horizon)`，主体、物品、来源、版本和臂须匹配。前置观察期不计入。只有无洞、水位至少为 `end+horizon` 且分母等于来源声明时才成熟。计数用整数，最终一次除法，空分母为 `NO_DATA`，未成熟为 `INCOMPLETE`，两者 CTR 都为空。缺执行证明保留分母，禁止训练和收益结论。
3. **输出。** 在 `AbEvidenceJob` 保留前五列及现有 `basis,policy_version,window_state,unique_visible,unique_clicked,visible_ctr` 和排除计数。复用现有 `input_sha256` 和 Plan 已输出的 start、end、horizon、watermark、sourceAccepted，严禁重复创建同名列，明确全批字段在每臂行重复，解析时验证一致且只读一次。`console/src/components/experiment/abReport.ts` 与 `ReportBasis.tsx` 区分原始、调整、旧交付、沙箱可见和已核准可见。旧文件无证据字段时只显示原口径，部分字段或跨行不一致显示“证据不完整”，不以零代缺失。报表仍由现有授权文件入口读，不新建查询和采集表。
4. **判定。** 新增 `FrozenFeedbackParityTest`，以 [FrozenFeedbackTest](../../../recsys-offline/src/test/java/com/recsys/offline/FrozenFeedbackTest.java) 的 4 次可见 1 次点击为基准，报告总数为 4/1，CTR 为 0.25，臂计数相加一致，按用户首次分组保留交叉用户并单列污染，不平均各臂 CTR。对同一批具备完整训练上下文的样本，Bandit 为 4 次观测和 1 次奖励，25 输出 1 个真值正例，37 在分区剔除前同号标签一致。实验功效不足仍须阻断结论。分别注入水位少 1 ms、窗口右端点击、重复号异义、错主体、无洞但总数不符、合格点击晚到及重新冻结，验证旧结果原样可读。切回旧解析器时隐藏新增证据，正式来源和授权不变。Q4 未定只报告诊断。

<a id="remaining-27"></a>

### 27　隔离诊断入口和业务副作用

**现状。** [排序](#integrated-checks)和[召回](#recall-decision)各有专用 POST。`RecommendOrchestrator.compute` 即使不写缓存也可能执行实验、影子、指标和曝光。`SearchAdsOrchestrator.searchAds` 会经过完整广告管线。`FeedOrchestrator.feed` 会记频次。仅给旧入口传 `explain` 或只读数据库事务都无法隔离跨服务效果。

**实现顺序。**

1. **封住入口。** 在 [现有网关](../../../recsys-gateway/src/main/java/com/recsys/gateway/security/ConsoleWriteFilter.java) 和引擎同时校验 [诊断契约](CONTRACTS.md#batch-debug)。新增 `DiagnosticDecisionController`、`DiagnosticAccess`，保留原两种 POST 形态。启用时网关与服务同时鉴权、可信 edge 身份、ADMIN、固定试验主体、相同 scope 和资源授权缺一不可。原排序补齐响应前复核，原召回保留双查。仅在服务端按模式标记 DIAGNOSTIC。客户端提交 source、用户号、权限、策略路径、计费标志一律拒绝。无权者在获取清单、候选和历史之前返回。限流与审计独立于推荐曝光。
2. **只注入读取能力。** 将 `DebugDecisionController`、`RecallDecisionController` 可复用部分下沉给 `DiagnosticSnapshotReader` 和 28 的计算器。PG 用隔离数据集的只读角色，Redis 只给固定前缀读权限，禁止在 miss 时回填、续期或取线上默认。模型只读本机已核对包，不允许临时下载或远程 embedding。输入读取限时，并在返回前按版本、删除水位、权限再核验。拒绝依赖未经审计的服务 Bean。用构造器依赖测试禁止引用业务写网关和完整编排器。
3. **拆纯函数。** `recsys-ad/SimulationJob.java` 的可复算候选与竞价逻辑抽成 `DiagnosticAuction`，只接受受控回放快照、已冻结报价参数、数量上限与随机种子。校验候选唯一、单位一致、非负、排序规则和支持的计价类型。当前单槽 CPC 支持范围外显式 `UNSUPPORTED`，不猜真实预算。多槽先用固定、无令牌的模拟中标列表测 `AdMixer.mix`，标明仅验证位置。FEED 复用同批自然候选和该列表，禁止调用 `AdPipeline.run`、`sandboxFeedCandidates`、投放准备、实验分配、频控和行为网关。广告路径的诊断覆盖与真实可计费交付分开验收。
4. **隔离旧路径。** [页面矩阵](CONSOLE.md#batch-1-ui)中六个调试入口在隔离模式只允许新只读调用。服务侧独立 `recsys.debug.decisions.isolation-required` 在专用诊断部署拒绝旧推荐解释、覆盖、搜索、广告和混排试跑请求，按服务端入口区分流量。共享部署不通过客户端标记免计费，旧公共 GET 保持业务契约。对旧解释和策略覆盖的可识别结果，在 `RecommendController` → `RecommendOrchestrator` → `ExposureLogger` 的来源分类中排除正式导出。对无法证明来源的旧记录统一按旧交付处理。单独的沙箱提交、回执页不复用诊断结果。
5. **历史与审计。** 保留本次会话内受权历史，服务端 `DiagnosticHistory` 只在隔离部署内存保存脱敏结果，按 scope、操作者、主体、模式、批次分区，最多 64 批、每批 128 KiB、5 分钟，撤权立即拒读，过期、重启、换实例缺失返回不可用。未获 Q3 保留许可时只对合成快照开启。回看重新授权、匹配原冻结版本，不重新推理或访问业务写服务。审计只留时间、操作、脱敏对象引用、批次、模式、结果码和耗时，禁止查询词、候选明细、向量、原始身份和令牌。只允许独立诊断计数、指定访问审计和内存历史。

**反例和停止。** 新增 `DiagnosticIsolationIT`。启动独占 PG、Redis 及实际消息通道，静止后台任务，先对对照请求确认探针能捕获写入，再对成功两次、超时重试、历史回看、撤权、伪造来源、模型缺件、并行压测做前后差。比对业务行与版本、Outbox/Inbox、消息位点、Redis 键值和写命令、正式指标增量，并断言曝光号、归因、行为、交付记录、实验分配、Uplift、预算预占、账本、频控、GD、DCO、影子执行和外部调用 **全部为零**。超时后等在途排空再验，不能只数行。功能关停先拒新 POST、清理会话，保持专用部署的旧入口禁用；不回退到会产生曝光的 GET。

#### 27 的合成样本实现与复验范围

默认不开启。仅在已有独立鉴权、特征库和数据源的联调栈中，将 [扩展配置](../../../docker/compose.decision-extensions.yml) 叠加到 docker/docker-compose.yml，使用 apps、console 两个 profile，重建控制台。扩展配置绑定 v2 反馈口径，启动前需在隔离 Redis 发布有效的特征清单。预先指定正整数 DEBUG_TEST_USER 和与授权 scope 一致的 FEATURE_RELEASE，网关和引擎配置相同的非默认内部密钥。管理员按 [资源契约](CONTRACTS.md#batch-debug) 分别获授 view。不要在共享服务启用 isolation-required，它会阻断普通推荐、搜索、搜索广告和混排。关闭时令 DEBUG_EXTENDED=false 并重启引擎，保留入口隔离，清除单实例内存历史。原排序和召回 POST 按原有开关独立控制。

控制台构建开关为 VITE_CONSOLE_FEATURES=decision-extensions。扩展请求每实例每分钟 120 次，上限 8 并发。六页只展示授权清单中的固定合成数据，浏览器只保留最近 10 个回看引用。召回从两组冻结倒排按种子配额读取并取最高分，推荐和搜索共用合成候选，排序可对照规则 v1 和已核验的 ONNX，或单独比较两种重排。广告仅比较单槽 CPC，混排仅验证位置。未接入真实查询、外部模型、线上索引、预算或计费。不可据此判断真实模型质量。

用 `mvn -pl recsys-rec-engine -am test -Dtest=DiagnosticIsolationIT,DiagnosticApplicationIT -Dsurefire.failIfNoSpecifiedTests=false` 运行两组独占容器测试。

- `DiagnosticIsolationIT` 用真实监听器消费对照事件，停机后通过 MockMvc 验证并发、超时重试、迟到撤权、伪造来源和历史请求。比较 seen_record 行版本、Kafka 分区末端和消费位点、Redis 已看集合和持久化变更计数。
- `DiagnosticApplicationIT` 启动完整引擎，通过环回 HTTP 验证签名身份、六种场景、历史和旧入口。先以真实曝光组件和预算更新验证探针，再比对业务表语句级触发计数、预算行版本、归因、Redis 指令、业务计数器和计时器。交付、行为、广告及账务迁移在同一独占 PG 实例执行。应用安全链使用测试签发的内部令牌，授权引擎、外部向量客户端使用模拟对象。测试没有经过实际网关、远端授权服务或物理分库部署。
- `cd console && npx playwright test -c playwright.decisions.config.ts` 验证模拟接口的六页交互。以上证据仅针对隔离样本，不能作为开放真实数据的依据。

<a id="remaining-28"></a>

### 28　可复核的同批策略对照

**已接入的合成对照。** `synthetic-v2` 固定两个有序种子、每路配额、ItemCF 和 Swing 邻居列表。线上与诊断使用同一 `NeighborRecall` 按种子分配配额并合并最高分，线上保留首次出现顺序，诊断按分数降序、物品号升序截断。缺分片、异常分数、单分片重复物品或倒排乱序会使该侧不可用，保留另一侧并隐藏差值。完整空分片才可按空集比较。`DiagnosticApplicationIT` 先以真实 Redis 通道取得参照值，再删除测试索引，逐项比对 HTTP 结果的前三名和分数。`DecisionBatchTest` 另验合法空集、坏分片和固定候选 v1 规则排序，按原重排四位小数精度对照旧排序结果。

**ONNX 准入。** 仅对合成样本的 RANK 选项开放。在第 27 项的专用栈上追加 [只读排序包挂载](../../../docker/compose.rank-bundle.yml)，提供独立核准的 RANK_BUNDLE_DIR 与 RANK_BUNDLE_SHA256。沿用引擎五维排序包，核验清单、模型、特征顺序、输入形状和动态批次推理。清单中 scope 与部署范围一致，datasetId 为 `synthetic-v2`，featureVersion 等于完整 FEATURE_RELEASE，vectorVersion 为 `none`，策略 probeRef 为 `catalog-a`。缺件或不匹配时不提供 ONNX 选项，不能改用默认模型。版本摘要包含实际会话和清单身份，响应前复核发生变化时整批返回 409。两侧只允许改变排序或重排之一，完整候选算完位次差后再截断。模型执行异常保留成功侧，不使用规则排序替代模型。

**向量重排。** RANK 在同一排序下比较 none、diversity、mmr、dpp 时只计算一次排序，两侧共享不可变候选和分数。catalog-a 的六维合成向量仅用于重排，与固定参数（类目上限 1、MMR λ=0.8、DPP α=1）一起纳入快照摘要，不改变 ONNX 输入。诊断复用线上贪心算法，计算完整顺序后才裁剪。缺行、维度异常、非有限或零范数、DPP 无法排完时该侧不可用，不按类目补齐，不生成差值。线上小池直出和缺向量时的类目逻辑保持原样。RerankVectorsPostgresTest 使用 pgvector 数据对照完整顺序的前缀和线上输出。

**计算限制。** 每批的计算阶段共享同一个单调时钟截止点。默认 `recsys.debug.decisions.timeout-ms=500`（1～10000），`recsys.debug.decisions.threads=16`（1～16）。线程数上限按 8 个在途请求各两侧设置，不排队。整批无法取得计算线程返回 429，部分拒绝标记 REJECTED，迟到标记 TIMEOUT。超时取消不等于原生推理已结束，未退出的计算仍占用线程，不能覆盖内存历史。该时限不包含鉴权与 HTTP 传输。

**复验。** `DiagnosticApplicationIT` 在临时目录创建五维测试包，用完整引擎逐项核对扩展接口与原 RankComparison 的真实 ONNX 分数、位次和变化量。`DiagnosticModelTest` 验证身份错配、模型中途变化、非法概率、超时、部分拒绝及过载。模型样例只验证接口与计算一致性，不作为真实模型效果证据。

**起点。** [RankComparison](../../../recsys-rank/src/main/java/com/recsys/rank/RankComparison.java) 对固定候选比较规则和 ONNX；[RecallDecisionController](../../../recsys-rec-engine/src/main/java/com/recsys/recengine/RecallDecisionController.java) 只比 I2I 与 Swing。扩展时保留两个兼容响应。新增 `DecisionBatch`、`FrozenRankInputs`、`DiagnosticComparisons`，分别由引擎、rank、引擎持有。优先从现有实现提取接受不可变输入的评分函数，避免诊断重写模型公式。

|步骤|固定输入、文件及输出|
|---|---|
|1. 建批|`DiagnosticSnapshotReader` 生成随机 batchId，冻结数据集、受权场景、决策 UTC 毫秒、时序种子、用户与物品特征、缺失掩码、已看、策略参数、实验快照、权重、模型/词表/索引版本及随机种子。跨库只用同一清单引用的不可变代。按版本化字段顺序、长度前缀、UTF-8 和原排序计算输入摘要，禁止把 HashMap 迭代顺序当作契约|
|2. 排序|输入显式候选时跳过召回与粗排并标 `FIXED`。全流程模式从固定召回池去重后只粗排一次，冻结有序 ID、召回分、特征、类目及向量。两侧复制同一输入，只改变白名单中的排序、重排，关闭影子和动态调参。输出 `preRankDigest` 及各侧实际执行证据|
|3. 召回|`RecallContext` 共享主体、种子、试验词、语料、过滤条件和配额。每侧独立执行指定通道，记录原始路数、去重、截断、耗时及空集原因。以物品号关联，保留最高有限得分，同分物品号升序。不能对不同候选声称是同候选排序差|
|4. 证据|`RankRouter.rankWithEvidence` 的请求、实际服务、原因语义复用到纯计算适配器。每侧输出输入摘要、实际策略与制品、各阶段耗时和状态，独立标明回退。未加载、输入不全和执行失败不得把规则分冒充模型分。缺少冻结输入的通道标为不可用，不临时重读|
|5. 发布结果|用 27 的受权结果返回，两侧限时共享同一绝对截止点，不能先后各等一轮。对时限前已完成的另一侧保留结果。超时、容量满、非法返回、缺件、单侧回退或不同批次时禁止计算跨侧差值。权限或清单在途中变化时丢弃整批|

**适配顺序与准入清单。** 先用 v1、onnx、I2I、SWING 证明新旧相同输入的顺序和数值，再按下表接入。每个被启用的算法至少一个可执行正例和一个缺输入反例。未配包或缺正例时清单明确列缺口，不计为已接入。

|代码来源|适配要求|
|---|---|
|`RankRouter` 的 deepfm、dcn、mmoe、ple|冻结训练词表、稀疏 ID、五/八维顺序及多头融合参数，实测输出行数、头和有限区间。禁止比较过程中通过全局配置切换 Bean|
|din、dien、sim|额外冻结最旧到最新的序列、padding、截断与长度，SIM 预筛条件同版。无历史时按模型约定或明示不可比|
|`RerankRouter` 的 none、diversity、mmr、dpp|只读同批融合结果、类目与向量。比较重排时锁定排序侧，记录实际重排器，缺矩阵或未知策略禁止隐式回退|
|`RecallChannel` 的 I2I、SWING、U2U、HOT、TAG、COLD|固定近期种子、邻居、热门榜、类目和冷启随机种子。预载只读快照，禁止走线上懒加载写路径|
|VECTOR、SEMANTIC、LEXICAL|固定空间、词典、查询样例和索引，禁止从输入传地址。向量近似检索按相同索引和参数记录可复现范围|
|TWO_TOWER、MULTI_INTEREST、GRAPH、GENERATIVE、TIGER|绑定双塔模型、兴趣头、图向量、语义 ID、解码器与 beam 配置，逐项核对数据集、维度和词表。任一版本冲突不得拼装|

**比较判据。** 两侧均实际完成、证据齐全且固定维度相同才可比较。排序校验输入候选集合完整，截断前缺行、重行、非有限分拒绝；差值 `rankA - rankB` 为正表示 B 前移，以 1 起算。召回报交集、A 独有、B 独有、并集和交并比。两边都空时比值为空，一边合法空时比值 0，超时不等于空。例 `A=[7,9,3]`、`B=[9,7,4]`，交集 2、各独有 1、交并比 0.5；若是固定同候选全量排序，因集合改变必须判不可比。不同版本的历史批仅展示自身，不做显著性检验。

**验收与回退。** `DebugDecisionControllerTest`、`RecallDecisionControllerTest` 扩展超时、撤权与版本漂移；新增 `DecisionBatchTest` 断言读取次数、摘要稳定性和并发不串批，逐算法用真实隔离包或测试索引做固定输入回放。受控时钟与种子相同，除批号和耗时外输出应相同。移除单算法准入先停止新批，保留历史的原始实际执行证据；整体退到现有两种隔离 POST，同时维持 27 的禁写边界。

<a id="remaining-29"></a>

### 29　广告和混排的时间、并发与资源预算

**先分调用性质。** 当前 [AdLane](../../../recsys-ad/src/main/java/com/recsys/ad/AdLane.java) 已有每个正用户一个在途限制和 MDC 恢复。[四路召回](../../../recsys-ad/src/main/java/com/recsys/ad/JdbcAdRecallService.java) 每路 1 工作线程、2 排队，同享默认 1000 ms；[旧混排](../../../recsys-rec-engine/src/main/java/com/recsys/recengine/FeedOrchestrator.java) 的 4 线程、0 排队仍在 `join` 等待。需要区分下面三条调用。

|调用与修改位置|允许的并发及失败行为|
|---|---|
|`JdbcAdRecallService.recall` 的关键词、语义、定向、热门|四个独立池，按剩余预算提交，按截止点前实际完成的结果合并。空候选、拒绝、下游错和超时分开计数。相同 adId 的来源优先级及最大分规则不改|
|`feed/FeedDeliveryService.plan` → `AdServingGateway.sandboxFeedCandidates` → `FeedCandidateService`|只在尚未冻结计划、无资金效果的候选阶段并行。先固定 operationId、请求配置和实验参数，满足发起条件才提交，当前线程取自然结果。无自然候选不准备广告。频控不可读、候选超时或拥塞时锁定 `CANDIDATES_UNAVAILABLE`，合法空集为 `NO_ELIGIBLE_ADS`。迟到结果不得修改冻结计划|
|已冻结的 `prepareSandbox` 以及旧 `FeedOrchestrator.loadAds` → `SearchAdsOrchestrator`|前者逐槽保持原有 `findSandboxPreparation(childId,subject)`、原号幂等、进度和 fence。响应丢失查原交付，未知不能当拒绝或重算。后者可能已经扣费，没有等价的可靠回查，禁止套用纯候选超时。旧池满时提交前降级，已接收调用排空，不新增重试。低延迟试点关闭旧广告扇出，仍保留自然结果，不自动迁移旧计费|

**预算算法。** 在 `AdProperties` 下新增类型化 `recall.lanes` 及 `feed-candidates` 组，启用默认 false。`AdExecutionConfiguration` 按进程和角色装配受管 `AdLane`，进程内与独立投放端使用同样的 `AdDeadline`。请求入站记录单调时钟，预算从排队前开始。对本次请求固定一次配置：

- 令 `D=min(入站剩余截止点,开始+B)`，`C=min(D-合并及响应预留,开始+广告上限)`。每个阶段 `remaining=min(C-now,本阶段上限,父调用剩余)`。非正时拒绝发起，出队、拿连接、发 SQL 和合并前重新计算。自然结果仍受原时限约束，不把整个预算重新给广告或每个下游。准备写的状态推进沿用可靠交接，不能用延迟指标隐藏未决。
- 例：仅隔离配置 `B=800 ms`、预留 100 ms、广告上限 500 ms、排队上限 40 ms。入站已耗 120 ms 时广告至多余 380 ms；取连接再用 60 ms 后 SQL 至多余 320 ms。`GrpcAdServingGateway` 给候选 stub 显式传递更小的 deadline，`GrpcDeadlineClientInterceptor` 只兜底。`SandboxDeliveryGrpcService` 取 Context 剩余时间，不传跨机器单调时刻；进程内适配器直接传预算。两侧不叠加重试。
- `AdRepository` 及读 Mapper 仅在可保证时限的专用读连接上执行。用取连接前的非阻塞许可限制排队，按数据源配置硬等待上限，剩余不足或无许可直接放弃该路。取到连接后用短只读事务及 Mapper XML 中的事务局部 `statement_timeout` 限制 PG 执行，复验归还后连接配置。Redis、向量读及网络另设有限 I/O 超时。当前默认 3000 ms 取连接与 800 ms RPC 的组合不能保证上述示例；不具备短超时和连接余量时禁用该配置，不热改共用池。

**容量与取消。** 初始保留四路 1+2、旧混排 4+0，新增纯候选协调池试验值 4+0，线程 core=max、零空闲回收、命名、AbortPolicy。父子分池，不用调用线程兜底。每路所需线程估算为 `ceil(每实例每秒请求 × 路命中比例 × 平均占槽秒 / 目标利用率)`，排队容量不超过 `floor(可持续每秒完成数 × 允许排队秒)` 和内存限额。对每个物理库逐实例求和 `Σ(副本数 × 各路线程 × 每任务最大同时连接) + 自然、旧投放、后台及预留连接 ≤ 库配额`，并单查池上限。例两投放副本、每路同时一连接，四路合计至多 8，需另计协调、主库和分片连接，超额拒绝配置。到达速率另用按部署总量与受权主体限流，匿名只受全局限制，不能让伪造用户绕过。

新增带状态的任务包装，`QUEUED → RUNNING → EXITED`。入队失败或成功移除未开跑任务只释放一次；已开跑任务只在底层退出的 finally 释放用户、池和连接许可。禁止只取消 CompletableFuture 导致排队任务跳过 finally。提交捕获不可变业务上下文和追踪，执行恢复原上下文，不携事务、会话密钥和连接。中断保留中断位。停机先拒新，排空在途和回查未决，再关池。

**验证与回退。** 扩展 `AdLaneTest`、`FeedDeliveryPostgresTest`、`SandboxDeliveryGrpcTest`，新增 `AdDeadlineIT`。在进程内和回环 gRPC 均测慢 SQL、耗尽连接、卡住 Redis、断连、单人热点、全池满、取消前后、准备写成功但丢回复、旧请求迟到及自然失败。按[负载规程](VERIFICATION.md#batch-load)记录每路队列、拒绝、等待、底层退出、在途、连接与尾延迟。纯广告失败不得减少固定自然结果，未入选槽预占为 0，重复准备至多一个效果，停压后无遗留许可和串号。回退先关新候选并行，再排空，不切到旧扣费链路作兜底。

<a id="remaining-31"></a>

### 31　跨实例热点、迟写与缓存故障

**选择。** [已有机制和开关](#feedback-generation)涵盖反馈事务代号、Redis 同槽投影、页内核验和 [CandidateFlights](../../../recsys-rec-engine/src/main/java/com/recsys/recengine/CandidateFlights.java) 单实例合并。首轮保留每实例一次回源，先证明总回源有界。分布式锁需要处理锁过期、接管和网络分区，只有实测多副本回源超预算才另评估。缓存只保存可重算候选，不能承担交付、撤权或计费裁决。

1. **固定范围。** 在 `RecommendOrchestrator.compute` 增加 `CandidateScopeFactory`，用长度前缀编码 scope、来源、独占命名空间、用户、场景、有效条数、冻结实验和配置摘要、实际策略、向量/索引/特征代、反馈策略及 `SeenGeneration.keyPart()`。与 [RecCache.Scope](../../../recsys-rec-engine/src/main/java/com/recsys/recengine/RecCache.java) 的 v3 载荷同查，变更编码换命名空间。验证 `ExperimentService.freeze` 已含的维度，缺少的加入摘要，不重复取“最新”。新路径只覆盖允许缓存的普通、无查询的旧兼容请求，保留解释、策略覆盖、本人和实际执行证据请求的旁路。来源未知、代号倒退或校验失败不读取旧结果。
2. **读取和合并。** `freeze(g0) → get → 校验页内 ID → 必要时 enter(scope) → leader 二读 → 有界回源 → 交付前核对 → 各自签发`。页内重合的失效也必须进入同一合并流程，避免所有实例同时回源同一失效页。二读不能重用已判失效内容。跟随者等待 `min(coalesce-wait-ms,请求剩余)`，不得取消首请求。等待者和首请求都在曝光、分发及写入之前复核 g0，发现换代放弃原结果，终结本次共享占位，返回可重试的 503，不在同请求无限循环。核对之后才发生的并发点击以新请求读取代号为界，旧填充只能落在原键。
3. **有界降级。** 保留 128 个计算范围、每范围 32 个等待者、默认 400 ms 上限，新增每实例 `CandidateOriginBudget`，覆盖本路径缓存 miss 和缓存故障旁路。拿不到许可立即 503，禁止旁路压垮 PG。按 29 计算扣除其他负载后的允许并发。未知反馈在 strict 模式拒绝，兼容模式只允许有界无缓存重算并记录原因。未满页、不合法、重复、带曝光号或空候选不存储。活跃五分钟取更短 TTL，保持向下抖动、不续期，禁止全量删键或把旧代续成新代。
4. **恢复。** PG 触发器和 Redis 投影各自是独立模式，不混合代号。缺元数据、集合基数不符、恢复旧快照或换源时先停新缓存读写，校验来源水位和重放结果，重建使用新纪元和命名空间，所有副本核对同版后再开放。仅凭基数不能识别等量替换，必须独占投影写入者；恢复时逐项对账。撤权、偏好硬过滤及删除水位不得由缓存替代。
5. **观测。** 在 `recsys.recommend.result.cache.events` 增加固定 reason 区分 leader、跟随、等待超时、换代、来源故障、回源拒绝和写失败。记录每实例峰值、计算次数、读写失败和过滤后满页率，不以用户或键作指标标签。

**确定性用例。** 扩展 `CandidateFlightsTest`、`RecCacheRedisTest`、`RecommendIntegrationTest`、`FeedbackGenerationTest`，新增 `CandidateMultiInstanceIT`。用两台引擎进程共享同一独占 Redis，分别跑直读 PG 与副本模式。每台并行 8 请求，锁存器保证全部到达同一冷键后才释放，在无故障、未换代且未到期的一轮中最多 2 次计算，16 次完整 3 项交付得到 48 个不同曝光号。阻塞旧代写入并提交点击，再从另一实例请求，有替代内容时无重复。重放同事件不升代，删除最后引用只升一次，断库、迟到旧写、回档换纪元、过期风暴和等量换集合各自留证。全看完允许既有兜底，硬屏蔽零漏出。对真实压力另跑[混合负载](VERIFICATION.md#batch-load)。回退先禁新命名空间读写，保留投影，等原 TTL 耗尽且源一致后再开旧路径。

<a id="remaining-32"></a>

### 32　旧作业分批迁入持久运行账

<a id="dataset-check"></a>

**已实现的范围**　`dataset-build` 的第 1 版计划 `DATASET_CHECK` 依次执行目录和评分核验。第 2 版计划 `VECTOR_BUILD` 先执行同样的核验，再运行 `ITEM_VECTOR` 和 `USER_VECTOR`。第 3 版计划 `CF_BUILD` 在来源核验后运行 `ITEM_CF` 和 `USER_CF`。第 4 版计划 `INDEX_BUILD` 在来源核验后构建 SWING、HOT 和 IDF。第 5 版计划 `SAMPLE_BUILD` 构建时间点特征、单目标与多目标样本。第 6 版计划 `QUALITY_CHECK` 复核已成功的向量与热榜。六版都要求已导入的 MovieLens small 版本，不清空训练数据，不更新线上指针。四套预置管线复用同一批计划和成功回执，见[冻结管线调度](#dataset-pipeline)。

**隔离执行**　训练库已有 `training_v1` 发布版本。设置只读 `DATASET_JDBC_URL`、`DATASET_DB_USER`、`DATASET_DB_PASSWORD` 与已挂载的原始文件目录 `MOVIELENS_PATH`。独立运行库按顺序应用 `db/jobs/V001` 至 `V009__quality_check.sql`，设置 `JOBS_JDBC_URL`、`JOBS_DB_USER`、`JOBS_DB_PASSWORD`。继续使用原有 `JOBS_SCOPE`、`JOBS_PLAN_DIR` 与受控文件签入方式。只从绝对目录读取 `<pin>.json`，pin 是已核准的完整文件 SHA-256。计划必须恰好包含以下字段。

|字段|含义|
|---|---|
|schemaVersion、pipeline|整数 1 和 DATASET_CHECK、整数 2 和 VECTOR_BUILD、整数 3 和 CF_BUILD、整数 4 和 INDEX_BUILD、整数 5 和 SAMPLE_BUILD、整数 6 和 QUALITY_CHECK，严格配对|
|dimensions|仅第 5 版必填，整数 5 或 8。其他版本禁止出现|
|vectorPlan、indexPlan|仅第 6 版必填，分别为已成功的第 2 版和第 4 版计划文件 SHA-256。其他版本禁止出现|
|vectorVersion|第 2 版必填，其他版本禁止出现。用 VectorRevision.of 绑定 scope、datasetId、cutoff 和本机模型，取 64 位小写十六进制版本|
|scope、datasetId|运行范围与已发布数据集的 64 位小写十六进制摘要|
|businessWindow、cutoff、revision|窗口、原导入截点均为 Unix 秒，窗口不早于截点，修订号为正整数|

```sh
java -jar "$OFFLINE_JAR" --job=dataset-build --action=VALIDATE --plan-sha256="$pin"
java -jar "$OFFLINE_JAR" --job=dataset-build --action=REGISTER --plan-sha256="$pin"
java -jar "$OFFLINE_JAR" --job=dataset-build --action=RUN --plan-sha256="$pin"
```

预检比对文件、已发布库头与物理总数。执行时目录按物品号、评分按用户号和物品号分片，每片约 4096 行，同一用户不拆开。逐行比较原行号、内容和时间，检查点仅含版本、摘要、行数和排序偏移。每片计算前后在短事务中核对租约，单次查询限时 30 秒。失败或租约到期后，用原计划加 `--action=RESUME --run-id="$run" --expected-version="$version"`，重验已保存的片后才接续。已提交片漂移须停下核对数据，不能覆盖旧片。停止运行中任务用相同参数改为 `CANCEL`，保留账和检查点。成功后重发 RUN 返回原回执。只读视图 `jobs_api_v1.build_outputs` 提供成功运行的摘要和数量。旧巡检视图及投递仍限定 RELEASE_AUDIT，未授予新访问权限。

**第 2 版运行条件**　设置 `EMBEDDING_PROVIDER=local`，通过 `BGE_MODEL_PATH`、`BGE_VOCAB_PATH` 指定项目 BGE 模型和词表，使用空查询前缀。预先创建仅运行账户可访问的 `JOBS_VECTOR_DIR`，使用无符号链接的真实绝对路径和支持硬链接的本地文件系统。预检和登记都要核对实际加载的模型版本。恢复要挂载同一目录。取消不需要读取向量。

**向量验收**　物品按标题和类型生成 768 维单位向量。用户只聚合截点内 4 星及以上的物品向量，均值归一化，无合格评分的用户跳过。两步分别按编号升序每 128 个实体一片。文件包含实体编号和向量，按敏感数据管理。先写临时文件，再用硬链接发布为 `<计划摘要>-<步骤>-<片号>-<文件摘要>.vec`，禁止覆盖。运行账记录版本、片摘要和行数。恢复先校验已提交片并重载物品向量，最终提交前再回读全部向量片。成功清单的行数含目录、评分、物品向量与用户画像四项。失败或取消后可能留下尚未登记的文件，现阶段不自动清理。成功回执不替代下游读取时的文件校验。

**第 3 版运行条件**　预建 `JOBS_CF_DIR`，目录权限、硬链接和恢复要求同向量目录。此计划不依赖 BGE 或 Redis。先核对来源，取截至截点的 4 星及以上记录，按时间和原始行号降序为每人保留最近 500 个不同物品。目标按编号升序每 128 行一片。文件为 `<计划摘要>-<步骤>-<片号>-<文件摘要>.cf`。空候选保留一行，成功清单按目标计行。文件包含用户编号和排序结果，按敏感数据管理，未登记的文件不自动清理。

**共现归并**　两个入口共用 `DatasetIndexes.CfGraph`。MovieLens small 的正反邻接表能放入内存，按目标逐行读取所有来源的贡献，避免额外保存全量共现对。ItemCF 按用户历史长度降权，UserCF 按物品受众数降权并跳过超过 1,000 人的物品。合计完整分子和支持度后才做归一和前 50 名裁剪，同分取较小编号。UserCF 按邻居编号顺序累加最相似的 50 名用户贡献，再取目标历史之外的前 50 个物品。接管重建邻接表，核对已提交片后只计算未提交的目标片。更大数据集仍需验证内存上限和外部归并。

**第 4 版运行条件**　预建 `JOBS_INDEX_DIR`，使用真实绝对路径、仅运行账户可读写且支持硬链接的本地目录。只读训练连接须支持 PostgreSQL 内置 `pg_catalog.english`。登记、领取和恢复使用同一份已核准的计划文件，字段与第 1 版相同，仅替换版本和管线名。每个文件以 `<计划摘要>-<步骤>-<片号>-<文件摘要>.idx` 命名，上限 8 MiB，包含物品标识、候选或词条。恢复时挂载同一目录，保留原片。文件不写入在线缓存。清单行数包括来源行、SWING 目标行、热榜物品数、文档数及一份 IDF 快照。

- **SWING**　复用最近 500 个正反馈物品的历史。每个用户对只计算一次完整交集，交集大小在 2 至 200 之间时，每个物品对累计 `1/(1+交集大小)`。每个物品取前 50 名，每 128 个物品一片，保留空行。某次尝试首次需要计算缺片时才建立交集倒排表。单次构建最多保留 400 万个交集物品引用，超过时中止。扩大数据规模前需验证内存和外部归并方案。
- **HOT**　按现有冻结特征的全量口径，累计截止时间内所有正反馈权重，无额外时间衰减和 500 条裁剪。先按得分降序、物品号升序全局排序，再按名次每 128 条一片。其他窗口和衰减策略仍待单独验收。
- **IDF**　按物品号每 512 份文档一片。中间步骤 `IDF_DOC` 对标题与首个类别分词，同一文档每个词干只计一次，停用词文档也计入分母。全局归并后按原规则保留六位小数。预检和登记会查询整批语料的词典结果。登记将各片文档频次和词干映射的有序摘要绑定到输入身份。领取前重算，接管与终态前复核已提交片。发现变化后核对词典配置，按审批流程使用新修订，不混合两次统计。中间步骤不另计预置节点。

<a id="sample-build"></a>

**第 5 版时间点特征和训练样本**　预建 `JOBS_SAMPLE_DIR`，使用仅运行账户可访问、支持硬链接的本地真实绝对路径。特征片和 CSV 包含物品、用户编号与历史，禁止公开挂载。来源核验后按评分秒数及原行号排序，每 2,048 次评分一片。取从零开始的第 ⌊0.8 × 事件数⌋ 条记录所在秒作为全局切分点。若落在首秒，顺延至第一个不同的秒。切分点前归训练集，其余归验证集。只有一个时间点时拒绝构建。

- `FEATURES` 采用固定归一化上限与共享 FeatureAssembler 五维或八维顺序。先为同秒全部事件取快照，再按原行号更新统计。跨片时仍遵循该顺序。接管时重放已提交前缀的统计和两路随机流。快照用于隔离训练，不写入 Redis，也不代表第 47 项已发布新特征代。
- `SAMPLES` 仅将 4 星及以上作为正例，低星记排除数。仅有低星的片可只含表头。全批次没有正例则拒绝成功。若某一侧没有样本，训练入口仍会拒绝该文件。`SAMPLES_MT` 把每次评分视为交互，4 星及以上再记满意，序列只保留该秒之前最近 20 个正反馈，最新项在末尾，位置 0 代表未知。两者均为评分代理标签，不能当作真实曝光。
- 两路独立使用种子 42，在按物品号排序的目录中从随机起点环扫，每个目标最多取两个不同负例。排除该用户以前和同秒的全部评分物品，不查询未来行为。候选不足时按实际数量写入并登记缺额。

成功后单独执行 `java -jar "$OFFLINE_JAR" --job=dataset-build --action=EXPORT --plan-sha256="$pin"`。仅需受控计划、运行库和原样本目录。先核对已提交清单及分片摘要，再按特征事件逐片重算校验 CSV，合并时只保留一个表头。两路同时交接到 `$JOBS_SAMPLE_DIR/<pin>-<manifest_sha>`，重复调用只接受逐字节相同的文件。输出目录为 `single/samples.csv` 和 `multi/samples_mt.csv`，各带一份 v2 `samples.manifest.json`。时间戳以秒输入，导出用毫秒，截止时刻按原截点加 1 毫秒转为右开区间。给训练入口设置对应绝对目录 `RECSYS_SAMPLE_DIR` 和该路导出回执中的 `RECSYS_SAMPLE_MANIFEST_SHA256`。不得复用另一路的摘要。

**第 6 版冻结产物核验**　保留上游计划文件、运行账及 `JOBS_VECTOR_DIR`、`JOBS_INDEX_DIR`。登记和领取时核对两份上游回执、检查点摘要、作用域、数据集和截点，上游业务窗口不能晚于本计划。三个 QUALITY 检查点分别统计目录物品向量覆盖、全体评分用户的画像覆盖和预期热榜覆盖。逐片检查向量归属、维度和范数，复算热榜顺序与分值。只记录汇总数及来源摘要，接管和最终提交前复核。缺片或损坏时阻止提交，不补写上游。完成仅表示核验执行成功。广告校准、分布漂移及第 33 项放行规则仍由原专项独立判定。

<a id="dataset-pipeline"></a>

**冻结管线调度**　将清单和各子计划放在同一受控目录，分别按完整文件摘要命名。清单只含三个字段，`schemaVersion` 为整数 1，`preset` 为下表名称，`plans` 为对应顺序的子计划 SHA-256 字符串数组。子计划须同范围、同数据集、同截点、同业务窗口。质量计划引用的向量和索引摘要必须与本清单完全一致。

| preset | plans 对应的计划类型，按执行顺序排列 |
|---|---|
| ranking | DATASET_CHECK → SAMPLE_BUILD |
| recall | DATASET_CHECK → VECTOR_BUILD → CF_BUILD → INDEX_BUILD |
| quality | DATASET_CHECK → VECTOR_BUILD → INDEX_BUILD → QUALITY_CHECK |
| full | DATASET_CHECK → VECTOR_BUILD → CF_BUILD → INDEX_BUILD → SAMPLE_BUILD → QUALITY_CHECK |

```sh
java -jar "$OFFLINE_JAR" --job=dataset-build --action=PIPELINE_CHECK --plan-sha256="$pipeline_pin"
java -jar "$OFFLINE_JAR" --job=dataset-build --action=PIPELINE_REGISTER_RUN --plan-sha256="$pipeline_pin"
```

第一条只检查清单结构、文件摘要及依赖关系，不连接数据库。第二条由有登记权的操作者使用，逐项检查运行条件、登记并执行。质量模板也会构建缺失的上游。若只想核验已有产物，单独使用第 6 版计划。每项提交后回读成功清单，按序核对全部检查点和实际文件，再启动下游。子计划各自持久化，无单独的管线级事务。失败时保留此前完成的节点。按失败子计划的运行号和版本显式 RESUME，取消后须新修订，随后重发管线。导出、发布和线上指针切换仍须单独执行。

**XXL-JOB**　独立 `release-worker` 默认不加载此处理器。配置 `JOBS_PIPELINE_SHA256` 为该实例允许的唯一管线摘要，挂载对应文件并配置上述数据源与模型。先通过单项 REGISTER 登记全部子计划，质量计划登记前须有两份上游成功回执。调度中心使用 `recsysDatasetPipeline`，传入相同摘要，单分片。处理器无登记或接管入口，重复触发复核已完成节点，全部通过才回报成功。运行尝试记录 `xxl/<jobId>/<logId>`。停用时先停触发并排空在途任务，再移除该环境变量并重启独立 worker。

启用[全量特征回填](BUSINESS.md#generation-ledger)时，另需 V010、V011、[来源修订与水位确认](BUSINESS.md#feature-revision)及独立 Redis。只在本机配置的样本节点完成后写入待验版本。

**双执行器复验**　使用 [XXL-JOB 3.4.2 源码](https://github.com/xuxueli/xxl-job/tree/c2bbb46c9a3af8e2a69246728a452c606240b80e)，将 `XXL_SOURCE` 设为该目录的绝对路径。先在源码目录构建管理端，再从本项目根目录运行以下命令。测试启动临时 MySQL 8.4、PostgreSQL 16、Redis 7、调度中心和两个独立 worker，需可用 Docker 和本地端口。调度中心监听回环地址，执行器使用临时端口及独立随机令牌，在隔离网络中运行。

```sh
(cd "$XXL_SOURCE" && mvn -pl xxl-job-admin -am package -DskipTests)
mvn -pl recsys-offline -am test -Dsurefire.failIfNoSpecifiedTests=false \
  -Dtest=DatasetBuildPostgresTest#pipelineCallbacksAcrossTwoWorkers \
  -Ddataset.pipeline.admin="$XXL_SOURCE" \
  -Ddataset.pipeline.path="$PWD/recsys-offline/data/ml-latest-small"
```

两个调度任务分别投递给不同的执行器。测试暂缓第一个检查点写入，检查两次触发均送达、一方因已有有效租约返回 `JOB_ALREADY_RUNNING`，另一方完成两份清单。用调度任务号与日志号对照两条运行尝试。再由竞争失败的进程重放一次，移除临时特征首片后再重放，分别要求成功和 `JOB_INPUT_INVALID`。整个过程仅允许两次子计划尝试、两份输出和一个已回填版本，并校验没有创建活动指针。测试不接入现有管理端。

<a id="catalog-openai"></a>

<a id="catalog-openai-vectors"></a>

**OpenAI 公开目录向量回填**　独立运行 `java -jar "$OFFLINE_JAR" --job=catalog-openai-vectors --scope=local48 --item-budget=256`。先在独立派生库导入已校验的 MovieLens small 数据，按顺序应用 dataset 的 V001、V002，联合召回和状态查询还需 V003、V004。使用 `DATASET_JDBC_URL`、`DATASET_DB_USER`、`DATASET_DB_PASSWORD` 连接派生库。仅离线进程读取环境中的 `OPENAI_API_KEY`，`MOVIELENS_PATH` 指向原始公开文件。此命令产生 API 费用，不自动调度。

- 物品预算必填，取值 1 至 9,742。版本绑定文件摘要、范围、截点、模型、768 维和归一化规则。V002 每个库只保留一个版本，已有其他版本时改用独立库，不覆盖旧表。
- 作业独占数据库会话锁，按缺失的影片号取每批最多 256 条，逐条匹配校验过的原文件。仅将公开片名与类别发往 OpenAI Embeddings，不发用户信息、评分和搜索词，不调用重排模型。按响应序号还原顺序，校验长度、有限值和非零范数后整批提交。中断后检查已提交条数，重发同一版本会跳过已提交影片。请求已计费但未落库时，该批重跑可能再次计费。
- 物品齐备后，以截点 1537799250 及之前的四至五星评分为依据，在本地对同版物品向量求均值并归一化。无合格评分的用户保留冷启动。完整性核对、画像写入与版本发布同事务执行。发布成功后才可[接入本地 Docker](../../../docker/README.md#openai-catalog)。

**OpenAI 公开目录评估**　单独运行 `java -jar "$OFFLINE_JAR" --job=catalog-openai --item-id=1`。通过进程环境提供 `OPENAI_API_KEY` 和 `MOVIELENS_PATH`。仅接受项目已固定摘要的 MovieLens small 文件和截点 1537799250。运行会产生 API 用量，不加入自动调度。更换输入文件、任意文本、多作业或额外参数都会在外呼前被拒绝。

本地计算所选物品的 SWING 候选，最多 50 个。将参考电影和候选的公开片名、类别一次性提交给 [OpenAI Embeddings](https://developers.openai.com/api/docs/guides/embeddings)，用 `text-embedding-3-large` 生成 768 维单位向量。取余弦相似度前 20 名，调用 GPT-5.4 的 [Responses 结构化输出](https://developers.openai.com/api/docs/guides/structured-outputs)，设置 `store=false`，返回候选位置的完整排列。缺项、重复、越界、拒答或模型不符则终止。日志记录本地物品号、排序及两阶段耗时。每次执行重新计算，不覆盖已有 BGE 或线上重排配置。未接收个人查询，不外发评分、用户编号或向量数据库内容。该入口用于核对离线链路，不能据此推断线上收益或时延达标。

**长分片保护**　冻结构建每次领取独占一名计算线程。调度线程每等待 60 秒在独立短事务中按持有者、尝试序号、运行状态和未过期条件续租，租期 180 秒。计算单片、复核单片和最终回读分别限时 10 分钟。超时或续租失败时中断计算并放弃结果，退出最多等待 1 秒。即使计算线程暂未退出也不能提交检查点。取消不保证原生推理立即停止。旧巡检仍用原执行方式。

**边界与取舍。** [DagJob.DEPS 和 PIPELINES](../../../recsys-offline/src/main/java/com/recsys/offline/DagJob.java) 的四条预置管线共涉及 13 个节点。第一轮逐一转换这些节点，保留其他作业的显式处置清单。现有 [JobRunService.Work](../../../recsys-offline/src/main/java/com/recsys/offline/JobRunService.java) 已提供计算、分区摘要和同库发布。直接包一层 `OfflineJob.run` 仍可能先清表或覆盖 Redis，租约失效也无法撤回。选用冻结输入、分区不可变输出和运行库内单点发布。

**预置图映射。** 前两项由既有 `dataset-import` 在独占库显式准备，预置图只验证数据，不能自动清场。下表为新步骤名，括号内为直接输入。排序固定按原项目 ID 升序，区间左闭右开，分区边界随计划保存。

|现有任务|新步骤、分区与输出|完成条件和续跑|
|---|---|---|
|import-items|CATALOG_CHECK（datasetId），按物品区间读目录|行数、目录版本、摘要匹配。差异停机等待重制数据集，不补写|
|import-behavior|BEHAVIOR_CHECK（目录），按主体区间核评分和可用时间|外键、截点、总数和来源无洞，保留分片清单|
|backfill-embedding|ITEM_VECTOR（目录、编码器摘要），物品块生成独立向量片|维度、有限值、覆盖率、模型空间一致，续跑只算缺片，不在线请求远程模型|
|user-embedding|USER_VECTOR（行为、物品向量、25），整用户分区|只读正权重历史，校验向量范数和缺失用户数|
|item-cf|ITEM_CF（行为），按物品分片，逐行合并各用户的共现贡献|跨片先合计分子与支持度，再排序取 TopN，禁止先截断各片|
|user-cf|USER_CF（行为），按用户分片，逐行合并各物品的用户对贡献|同分固定顺序，校验无自邻居或重复邻居|
|swing|SWING（行为），按完整用户对计算交集，按物品分片归并|共享集合基于完整历史，合计权重后截断，与串行真值比对|
|hot|HOT（行为），按截点和物品累计后全局排序|核对全量总分及同分次序，其他窗口和衰减策略另验|
|idf|IDF（目录、词典版），按文档分区|文档内词去重，汇总文档频次与全局文档总数后再取对数|
|build-features|FEATURES（行为、目录、25），按实体及时间块输出|同刻无穿越、五/八维分开，按 47 生成待验代，不改在线指针|
|gen-samples|SAMPLES（FEATURES、25），按时间块输出 CSV 片|固定负采样种子、全局切分点及块起始状态，按时间合并并验清单|
|gen-samples-mt|SAMPLES_MT（行为、25），按时间块输出序列片|保留截点前短序列及统计，检查标签关系和填充方向|
|data-quality|QUALITY（物品向量、用户向量、HOT），按规则组|输出不含原始样本的计数与摘要，33 独立复核。计算成功不自动授权发布|

**其他可达入口。** 将 `OfflineApplication` 的独立分支和 `JobRunner` 可发现的作业做成 `PipelineCatalogTest` 断言。实现时每个名字必须归入以下一种，新增未分类任务预检即拒绝。后续迁移复用相同协议，先跑只读或隔离输出，两次同输入一致才可去掉旧触发。未转换的命令保留原独立入口，界面明确不可调度。

|分类|作业及迁移约束|
|---|---|
|已独立管理|`release-audit`、`release-worker` 沿用现有入口，`ad-simulation` 由广告侧命令和租约管理。`run-dag` 是旧编排入口，不作为子作业|
|冻结数据依赖|`catalog-openai` 仅供公开目录手工评估，显式调用外部模型。`dataset-preflight`、`dataset-import`、`dataset-vectors`、`dataset-features`、`dataset-recall` 作为来源或新代生成适配器；`import-tower`、`import-r9-embeddings`、`import-semantic-id`、`title-dictionary`、`backfill-multimodal` 按制品摘要和 ID 块校验。只能挂载匹配的隔离代，禁止原地导入|
|样本及模型|`gen-samples-impr`、`objective-samples`、`gen-ad-cvr-samples`、`gen-ad-uplift-samples`、`export-cvr-snapshot` 按授权快照、时间窗和分区留输出引用。`bandit-stats`、`cold-bandit-stats`、`train-ftrl`、`rec-calibrate`、`tune-fusion`、`eval` 按输入摘要、种子及模型版隔离，非可结合的迭代训练只允许从完整状态恢复或整步重算|
|报表与广告|`ab-report`、`ab-evidence`、`verified-experiment`、`ad-report`、`ad-attribution`、`ad-calibrate`、`ad-delay`、`ad-explore-stats`、`ad-ocpc`、`ad-quality`、`lookalike` 以业务窗、来源和分片为输入，仅登记新报表或模型摘要。`publish-reports` 需独立批准及条件发布|
|独立所有者保留|`sync-ad-event-log`、`sync-behavior-log`、`sync-item-catalog` 按原位点和目标投影去重，`billing-reconciliation` 按原账本对账。`seed-ads`、`sim-ad-events`、`sim-ad-uplift-data`、`sim-rec-events` 只准手工隔离造数。均不允许被预置依赖自动拉起|

**文件和事务顺序。**

1. 在 `recsys-offline` 新增 `DatasetBuildPlan`、`DatasetBuildWork` 和 `PipelineCatalog`，四个模板对应 `RECALL_BUILD/RANKING_BUILD/FULL_BUILD/QUALITY_CHECK`。复用 `Dag.plan` 展开原目标，替换前置检查，归并步骤单列，拒绝环、重名、未注册作业、任意路径和外部命令。固定 `schemaVersion,pipeline,scope,target,businessWindow,revision,datasetId,cutoff,policySha,inputs,partitionSpec,seed,codeRevision`；窗口和截点以秒计，输入只含摘要引用。`planId` 取原文字节 SHA-256，`inputDigest` 取排除 revision 的规范输入摘要，包含目标和算法配置。预检不投递，登记只供可信 CLI。
2. 追加 `db/jobs/V004__build_output.sql`，扩展 `jobs_v1.plan.pipeline` CHECK，保留 RELEASE_AUDIT。新增 `jobs_v1.build_output(run_id PK/FK, scope, target, manifest_sha, part_count, rows_count, published_at)`，按 `(scope,target,published_at,run_id)` 索引，通过 `jobs_api_v1` 新只读视图暴露摘要与数目。表列均注释。沿用 `plan` 业务唯一键、每计划唯一运行、每尝试唯一 fence 及 `(run_id,step,part)` 检查点。旧数据不回填伪成功。
3. `JobRunService` 保留原 `Work` 适配器，给新 Work 额外传入只读的前置分区引用和尝试上下文。每次计算前校验依赖顺序与租约，耗时计算在事务外。新输出只在独占暂存目录按计划、步骤、分区、fence 创建，完成后按实际摘要不可变存放。一个分区检查点只含 `schema,inputSha,partSha,rows,bounds,stateRef?`，不含 PII、原文或路径。单个不超过 64 KiB，图至多 64 步、每步 1～1024 片。上限外先调整分区方案，不截断。需要历史的分区从截止前快照恢复或有序重放，不用最终态补早期特征。
4. 沿用 180 秒业务租期。隔离试验每 60 秒由独立受管执行器有条件续租，条件含 owner、fence、RUNNING 和数据库未过期时间，失联即停止新分区。单片有硬时限和取消检查，不续租已卡死进程。每片短事务中续租、保存检查点和推进计数，任一步影响行数异常整片回滚。接管升 fence，重验已提交前缀、字节摘要和前置引用，已确认的坏片暂停并新修订，不就地覆盖。旧尝试最多留下无引用暂存片。
5. 全部片验证后在事务外生成不可变总清单。`publish` 在运行库同一短事务中复查 fence、片数和摘要，插入 build_output、完成尝试和运行，不跨库更新 Redis 或调用发布服务。只有成功运行的清单可交给 33、47。交接按 runId 和摘要去重，响应不明先查同号。垃圾清理排除活动租约、检查点、发布、回滚和保留期内引用，首版只列孤儿清单。
6. `ReleaseAuditJob`、`JobCommandQueue` 把按 planId 分派抽成白名单解析器，旧计划字节和执行方式不变。`OfflineApplication` 为 `--job=dataset-build` 增加独立非 Web 启动分支，仅装配 `DatasetBuildJob`、`JobRunner` 和运行所需依赖，拒绝同时指定多个 job。`release-worker` 只装配已支持的执行适配器，`OfflineJobHandler` 增加 `recsysDatasetBuild`，XXL 只传已登记摘要。`JobCommandMapper.xml` 领取按执行器支持的管线过滤。先升级所有消费者并排空旧版再开放新命令，DRAIN 和 CONTROL 独立。控制台 `JobPages`、`JobConsoleController`、`ConsoleJobMapper.xml` 同步按管线核权和分页，见[命令协议](CONTRACTS.md#batch-jobs)。旧 CLI 与新入口隔离数据目录，切换后拒绝同目标旧触发。

**恢复与验收。** `RUN` 对同计划复用原运行；`RESUME` 只允许失败或已到期运行，须原 runId 和版本；`CANCEL` 与最终提交争同一行锁，只有先提交者生效。已取消不可续跑，明确重算另增 revision。命令失联先按原号对账，运行中不自动再算。扩展 `JobRunPostgresTest`、`JobConsolePostgresTest`、`OfflineJobHandlerTest`，分别在写片后、检查点后、总清单后、事务提交后掉电，双执行器并发接管，验证只有一条可见发布、无跳片及重复样本。四图各跑串行基准和断点恢复，同版主键、数值、次序、样本摘要一致。切回时先拒新触发、完成或取消在途、只读核对，再允许旧命令读取原目录；保留新账和向前兼容迁移。

<a id="remaining-33"></a>

### 33　规则版本、告警与晋级判据

**现有依据。** [ReleaseQuality](../../../recsys-offline/src/main/java/com/recsys/offline/ReleaseQuality.java) 已覆盖五类来源；[V002](../../../recsys-offline/src/main/resources/db/jobs/V002__quality.sql) 已有报告、当前判定和告警。`release-v1` 的数据集计数、非默认覆盖、索引、成员、实际采用、回退和准时返回门槛保持不变。运行成功与质量通过分别判断，禁止取历史最佳运行代替最新结果。

**扩展步骤。**

1. `ReleaseAuditPlan` 的 schema 1/2 保持原解析和旧键。增加 schema 3 的独立 DTO，绑定 `policy=release-v2`、原字段、必需 `paritySha`、`buildManifestSha`、`extensionSha` 和计划适用策略列表。`scripts/prepare_release_audit.py` 只接受部署方受控摘要。`ReleaseChecks` 通过新只读 Mapper 和受控快照读取来源；`ReleaseAuditWork` 追加 `BUILD/DELETIONS/CALIBRATION` 步骤。`ReleaseQuality` 按版本选择编译期规则；规则名与策略在同 run 内唯一。v3 的规范输入摘要必须追加三份新增摘要和排序后的策略清单，`ReleaseAuditJob`、`ReleaseChecks` 中原来仅对 v2 校验黄金样本的分支同步覆盖 v3，禁止以未知版本跳过对照。旧 `DataQualityJob` 和 `DataQuality` 的分箱、ECE、PSI 计算保留，不将报告文案解析成准入。
2. 新增检查如下。门槛为隔离测试选择，Q1、Q4 批准前不得据此放量。分母为零不通过必需规则，计数比较沿用整数交叉相乘。没有适用数据的可选算法在固定计划中标明，不得看完结果再删除必需项。

|新增项与影响|计数或公式|隔离判定|
|---|---|---|
|BUILD_MATCH / ALL|按 32 总清单预期片数对照同批且摘要正确的片数|MIN 1，缺输入或跨版本阻断全批|
|FEEDBACK_MATCH / ALL|25 各消费端逐条契约一致数 / 应比数|MIN 1，代理标签混入真值直接拒绝|
|INCREMENT_COMPLETE / ALL|从上个已确认高水位至本次冻结位点，逐分区核对无洞数 / 应读分区数|MIN 1，位点倒退、未登记新增分区阻断|
|DELETE_SAFE / ALL|47 删除样例在当代和回切代均不可读数 / 应核样例数|MIN 1，必须带合成删除探针，不用零删除声明通过|
|MODEL_MATCH、ADOPTION、FALLBACK / 每个准入模型|匹配摘要且探针通过成员 / 预期成员，实际采用及回退各除以请求该策略的有效次数|沿用 ONNX 的 MIN 1、MIN 0.99、MAX 0.01。无对应真实计数时不从 ONNX 外推其他模型|
|CALIBRATION_SAFE / OBJECTIVES|37 预先约定的必需头中通过保留集检查的数量 / 必需头数|MIN 1，只阻断五目标。报告按头附 n、覆盖、ECE、Brier、AUC 或 MSE，缺段不可声称改善|
|PSI、各路独有贡献|同分箱的基线与本期分布，或独有数 / 返回数|记录 PSI 原值与既有分级，独有贡献只观察。缺基线明确 UNKNOWN，不能用其他日期自动补齐|

3. 将未归一化的标量、分箱和分组明细放入不可变扩展报告，追加 `db/jobs/V011__quality_detail.sql` 中 `quality_detail(run_id,metric,strategy,group_code,report_sha,sample_count,value,baseline,reason)`，主键前四列并外键指向 quality_metric。与比率不同的 PSI 用独立 `PSI_OBSERVED` 可选计数表示是否完成观测，绝不将大于 1 的 PSI 塞入分子分母。扩展报告及 `quality_report` 绑定同一计划与制品摘要，按运行号授权读取。表和列加注释，视图只公开聚合。`ReleaseQualityMapper.xml` 同事务写报告、指标、明细、更新当前头、追加告警和完成运行。
4. **判定次序。** 来源异常、计数非法、未来观测为 UNKNOWN，合法零分母 NO_DATA，已到有效期 STALE，其余为 PASSED 或 BREACHED。有效期取业务窗加 900 秒、来源截止、制品有效期和适用特征年龄期限的最小值。以数据库时钟判定，恰好到期即停。强制检查预期规则集合和报告数，ALL 必需项失败关闭基础资格，单策略失败只封该策略。新建待验版本不得借用旧版成功报告。晋级时重新核实策略适用、scope、目标、数据集、版本、摘要、时间和撤销状态。
5. **告警和处理。** 同 `scope,target,metric,strategy` 按 `(business_window,revision)` 单调更新。相同次序不同摘要拒绝争用，旧报告只留历史。首次异常或到期写一条 OPEN，持续异常只更换证据，后续新鲜通过才写 RECOVER。运行重试和过期扫描共用唯一键。控制台只读展示原因、时间、关联运行和处理建议，不新增外部通知。缺片查 32，特征差异查 47，实际采用下降查 46 成员，校准退化查 37。

**候选与运行证据分开。** 新增 `extensionSha` 指向受控清单，含 `schema,scope,target,buildRunId,datasetId,featureRelease,featureSha,memberSetSha,phase,evidenceRefs,expiresAt`，每份引用另验原文摘要、成员、观测期与计数。`phase=BUILD` 只验证静态产物、特征和删除，能允许隔离探针，不能晋级。`phase=REPLAY` 从已授权独占组的 46 探针取实际合成回放计数，逐成员、逐策略在相同窗口去重汇总，校验采用与回退之和等于请求数，只允许对应的隔离阶段。先用 BUILD 证明申请探针，再用执行号及测量摘要生成新修订的 REPLAY 证明供核验方读取，不要求执行前已有自己的回放结果。两阶段按不同 target 标识分离当前告警；真实运行的原 `ServingSnapshot` 仍按原受权目标单独校验，禁止把预演请求混入线上计数。

**验收与回退。** `ReleaseQualityPostgresTest` 增加阈值相等与相差一条、0/0、未知、全默认、空分区、异常 PSI、窗口到期、并发旧报告覆盖、撤权和缺成员。先失败两轮，再成功、到期、重跑，逐条核 OPEN/RECOVER，不得重开同一事件。调整阈值用新策略修订，停止新计划并保留历史。旧规则缺新增必需证据时维持新版本禁止晋级。
