# 高级召回、反馈与混合负载

[执行顺序](README.md) · [环境和记录格式](LAB.md) · [原设计与实测](../SERVING.md#published-indexes)

<a id="item-04"></a>
## 04　四路召回独立复核

**起点与改动。** 既有 `LocalIndexesIT` 用真实模型与派生库、固定用户历史。保留它作为安装探针。新增 `scripts/batch2_recall.py` 做独立数值计算和对比，在 `recsys-rec-engine` 与 `LocalIndexesIT` 同包新增 `RecallCohortIT.java`，通过真实行为读取和 [PublishedRecall](../../../../recsys-recall/src/main/java/com/recsys/recall/PublishedRecall.java) 取候选。核对 `DatasetRecallJob`、`RecallArtifacts`、`PublishedRecallMapper.xml`、`TwoTowerRecaller`、`MultiInterestRecaller`、`GraphRecaller`、`TigerRecaller`。不把调试面板的 ItemCF/Swing 结果当作四路证据。

**准备。** 依 [原实包步骤](../SERVING.md#published-indexes) 在新库执行 dataset-preflight、dataset-import、dataset-vectors、dataset-recall。清单从有权的本地训练输出导出，摘要在导入前独立核定。先复现 local48 的 9,742 件与 609 份画像，确认用户 442 无正例画像。这些数量只约束相同数据版本。每个物理库只装一个召回包。留一套可回切的旧库和只读挂载，禁止在线替换单个模型。

- `cohort`　先复核用户 1 固定探针。再按冻结截点之前的不同正反馈数分 0、1～4、5～19、20～99、100+，逐层取固定种子排序前 20 人，不足全取并列分母。额外构造空史、全词表外、两种兴趣、同刻不同 ID、截断边界和同桶用户。实包人群与合成反例分别汇总。每条路线至少 1 个可命中的正例和 1 个不可用或无候选反例。
- `reference`　独立读取冻结 CSV、模型和时点事件，禁止用线上返回列表生成答案。先核单通道，后按同一用户跑四路合并及逐路拿掉的对照。固定模型、配额、过滤和排名版本。取 K=min(20,本路配额,合格候选数)，输出实际首位、重叠、漏召和多召，另留最终位置及淘汰原因。

|实现|参考计算|关键反例|
|---|---|---|
|双塔|`floorMod(userId,userBuckets)` → int64[1,1] → 用户 ONNX → 对物品逐个算余弦，降序、同分按物品号|同桶输入、重复向量、缺 schema、维度错。原固定输入前两名 2899、3439|
|MIND|按真实输入顺序保留最新历史并左补 PAD，逐兴趣分别取邻居，按物品取最高分再截断|全 OOV、相同候选在两兴趣出现、历史超限、错词表。原四个兴趣探针 1718、131724、52328、56286|
|LightGCN|同一 R9 版本查用户，再与物品矩阵逐行算余弦。无画像单列|孤立点、版本漂移、错行和删向量。原图近邻 1197，不额外要求图 ONNX|
|TIGER|从旧到新编码语义历史，加 BOS。逐层限制合法词表、log-softmax、按累积得分保留 beam。三级精确后按二级、一级前缀回退，排除历史，多次命中取最大联合概率|同码多物品、缺码、非法码、无命中、解码迟到。逐层对比码与命中层级|

**验收与回退。** 64 维精确检索比较有序 ID 与相似度，隔离浮点容差先定绝对 `1e-5`。真实并列先比同分集合及合同规定的次序，只有跨 K 边界且无次序约定才允许等分替换，列出替换项。TIGER 核对 token、合法前缀与排序。非空参考集重合率应为 1。无参考候选单报，不能算作命中。768 维内容近似索引只单列召回率与查询计划。每路输出原始数、去重数、独有数、最终入选数、超时和实际执行次数。无模型使用证据时，空列表不能判作正常空集。

`bad-bundle` 用新目录分别破坏单路文件、整包摘要、发布标记、scope 和数据集。整包不匹配须拒绝装载。可独立降级的路损坏时，其余路线结果与关闭故障路对照一致，故障路不得混入旧版。先撤本次接流，再整组切回旧库、模型、配置和缓存命名空间，重跑用户 1 与各层正例。全量训练集命中仅验证实现，离线收益须按时间再切训练并用未见标签复验。

**回归入口。** `recsys-offline,recsys-recall / ImportR9EmbeddingsPostgresTest,RecallArtifactsTest,R9RecallPostgresTest`。实包执行 [LocalIndexesIT 的环境与命令](../SERVING.md#published-indexes)。新增 `RecallCohortIT` 产出 `channels.jsonl`，独立比对输出 `recall-diff.json`。

<a id="item-07"></a>
## 07　反馈生效时间与双实例缓存一致性

**起点与改动。** [两种反馈代](../QUALITY.md#feedback-generation)已有 PG 触发器、Redis 同槽 Lua、单实例合并与严格模式。优先复用或补齐 [31 的 CandidateMultiInstanceIT](../QUALITY.md#remaining-31)，保留双实例各 8 请求、合计至多 2 次计算和 48 个曝光号的断言。仅对缺少的时序用例扩该类，在测试进程的候选返回与缓存写之间设可控屏障。新增 `scripts/batch2_feedback.py` 驱动两个独立引擎和实际消费者。追踪 `RecommendOrchestrator.compute`、`RecCache`、`SeenItemsFilter`、`CandidateFlights`、`FeedbackGenerationTest`、`VersionedSeenKafkaRedisTest`。屏障只在测试装配生效，不建远程调试接口。

**分两条路径取证。** 普通 `GET /api/recommend?userId=…&size=3&scene=feed` 关闭 explain、策略覆盖及强制证据捕获，确认实际命中后才测缓存。用户号仅来自隔离测试集。本人 `PUT /api/me/deliveries/{id}` 经 `personalCandidates` 旁路普通缓存，按 [15](INTEGRATION.md#item-15) 测真实接受到新交付的变化。两者分开统计，隔离的不同来源不得共用用户投影。旧操作 GET 保持原交付并继续核验权限。

1. `fresh-page`　每源各用独立库与实例。先执行 [feedback V001](../../../../recsys-behavior/src/main/resources/db/feedback/V001__seen_generation.sql) 或建立独占 Seen 组并核实起点。分别跑缓存关闭、`recsys.cache.candidate-checks`、`feedback-generations` 加 `snapshot-namespace` 与 `strict-freshness`。已看过滤开启。每轮固定四个合格物品，发三件并确认第二次命中。首次命中、TTL 中点、过期前一刻、过期后分别发首次点击、重复点击、单纯曝光和全已看。用实际剩余 TTL 触发，不能按配置上限猜到期时间。
2. `late-fill`　A 在读到代 g 后停在填充前，B 接受点击。分别观察事实提交和读源变成 g+1，B 新请求补位，再释放 A。若换代发生在最终复核前应拒绝旧结果。另将阻塞点移至最终复核后，允许旧写只落 g。A、B 交替读取 20 次，g 的迟写不得污染新代。加反向删除最后一条引用、同物品两条引用撤一条、事务回滚、同号双击。首次变动升代一次，重复和仍有引用时不变，回滚事实与代号都不变。
3. `unknown`　暂停独占消费者、制造重投、丢副本集合或元数据、基数错与断库。已确认读源不可用时严格路径 503，其余按既有策略旁路并留 `feedback_unknown`，禁将未知当空集写回。核对重启后重新投影、位点追平和首个新请求。用 8 个同源并发验证单实例共享一次候选计算、生成 24 个独立曝光号。再触发等待超时与容量拒绝，核对占位释放。双实例不要求全局只算一次。
4. `delay`　每源冷启动单记，暖机后拟取至少 100 个有效点击，前后分别在同实例和跨实例读。观察者记录 t0 发出、t1 受理响应、t2 首次确认源可读、t3 读到新代后的首个新交付。另记 DB 提交、发送、分区位点与投影时刻。报告 t1−t0、t2−t1、t3−t2、t3−t0 和轮询精度。若在响应前已可读则标“响应时已可见”，不报负延迟。到观察截止仍未可读计超时并单列下界，不能从分母消失。

**验收与回退。** 在已知源且仍有足够替代项时首个新请求重复 0、满 3、曝光号不复用。全看完按既有回退，硬屏蔽始终 0 漏出，单纯曝光不升代。输出 `feedback-latency.json` 与每代新旧页差异，缺 Q2 只测。先停缓存读写，副本失效时按既有权限切权威读，核完投影并等旧 TTL 耗尽后再启。回归 `recsys-behavior,recsys-rec-engine / FeedbackGenerationTest,EngineInputsPostgresTest,RecommendIntegrationTest,RecCacheRedisTest,CandidateFlightsTest,VersionedSeenKafkaRedisTest`，以及 [db 与 replica 长窗](../../runtime-correctness/RECALL_WINDOWS.md)。

<a id="item-08"></a>
## 08　冷启动、混合负载与过载恢复

**起点与改动。** [既有结果](../SERVING.md#share-hot)有 600 次候选和 870 次阶梯满额，同时出现单路拒绝。`RecallGatewayProbe` 只发小批请求且广告目录有替身。复用或补齐 [第一批负载规程](../VERIFICATION.md#batch-load) 的 `scripts/check_isolated_feed_load.py`，新增 `scripts/test_isolated_feed_load.py`，按计划到达时刻发送有界请求，独立采集网关、引擎、各通道、数据库与后台进度。沿用 `RecallCapacityProbe`、`ColdCatalogInitialization`、`MultiChannelRecallService`、`HotReadBudget` 及现有指标，冻结模型与缓存代。

|场景与执行顺序|负载及控制变量|必须记录或断言|
|---|---|---|
|`cold`|每组用新进程分别关闭预读、仅 initialize-catalog、require-catalog。空目录、短目录、正常、依赖断开与超时各一次|启动到就绪、首访、第二次命中。EMPTY、UNAVAILABLE、TIMEOUT、READY 可辨。强制模式未好不接流，存活独立，无预读曝光。5 秒预算、30 秒重探间隔内不并发预读|
|`engine`|按下方原命令，2 请求/秒 × 300 秒，600 名不同用户，size=3。独占与并行各跑，保留空库、短库及复灌顺序|600/600，短库 2、空库 0，复灌后不被旧空快照挡住。1/4/8/16 并发 × 10 轮 × 新用户/命中/同用户失效三组共 870 次，满额、页内唯一|
|`gateway`|同一数据通过独立 Gateway，不开 explain。先重复上述 600 次，再比较双实例。冷启动、正常与首次失效单列|计划到达、实际调度、排队、网络、端到端、有效非空与错误。足量确定性样本逐件核对。网关成功数不能取候选数|
|`mixed`|固定同一请求序列，比较独占、持续后台、后台加故障。每组预热 30 秒、正式 300 秒、恢复 60 秒，建议各三轮交换顺序|后台每 10 秒有实际进度或有在途证明，全窗覆盖。不足标无效。按业务类别逐窗列尾延迟与拒绝，不能只给平均值|
|`overload`|建议开放到达 2、4、8、16 请求/秒各 60 秒，在途上限单独固定 16。容量允许才升阶。分别慢 PG、慢 Redis、外部等待、广告池满、集中到期，最后停压|超过在途数记本地拒绝，超时计入失败。慢请求不得无限占池。停压 2 秒后做 20 次探针并继续观察 60 秒，比较队列、连接、未完任务和错误|

先保留第一批并发 1/8/32、开环 10/30/60、70/20/10 请求构成的独立对照。上表另加低速爬坡与搜索行为组合，用场景参数区分，不替换既有负载档。第二批混合窗口拟采用每 20 次 12 次普通推荐、4 次本人文本搜索、2 次独立广告试算、2 次行为写，使用不相交的合成用户和独立操作号。混合组先完成 [38 的词典和本人搜索写入预检](SEARCH.md#search-setup)，搜索用可用词法基线，广告走既有纯计算或独立模拟，不依赖 40 或 18，当业务接入缺失时仅报实跑组合。后台使用另一构建目录循环编译并在独立数据副本运行离线特征任务，同一资源预算内与在线进程竞争。预先记录热点键集合、输入序列、时限与随机种子。混合组与纯推荐分开，不要求搜索或广告每次返回 3 条。

**量化与门禁。** `计划数=未发数+已发数`，`已发数=成功+业务拒绝+系统错误+超时+取消`，按请求唯一终态计。吞吐量为成功数/实测秒数。按升序第 `ceil(p×n)` 取 P50/P95/P99，分成功与全部已发终态，另列调度迟到和失败。通道拒绝按本路尝试数，汇总直方图桶后求分位，保留实例重启和计数重置。记录 GC、CPU 限流、池活跃/队列、SQL 等待、回源、缓存、丢弃迟到任务、Kafka 积压。故障组预期有受控拒绝，零串号、零不明写、零无界增长，停压后 20 个正常探针满额且恢复窗结束无本次遗留任务。初始容量档未过或已批保护线越界立刻停升阶。缺 Q2 时只报告实测曲线与首个瓶颈。

**验收与回退。** 先 `bash scripts/test-recall-matrix.sh`，再串行跑 [网关、容量与反馈代命令](../SERVING.md#share-hot)，新增驱动最后跑。产物 `windows.json`、`channels.csv`、`recovery.json`。撤掉负载和故障，复核连接、退避与未决，逐个撤 `share-hot`、预读、强制接流策略，回到原快照再测。禁止靠延长召回时限、减少分母或只选最好轮次过关。
