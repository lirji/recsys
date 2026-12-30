# 转化模型、可信实验与增量效果

[顺序与前置](README.md) · [统一运行规范](LAB.md) · [现有样本与训练契约](../../runtime-correctness/CVR_RESULT.md)

**先分清四种对象。** 10/11 学习点击后的转化概率，12 核对自然可见曝光上的排序试验，23 估计广告机会的增量，18 用有效资格清算。分配用户、点击、最终可见和付款各自有身份与窗，不能拿同一张点击表推导全部分母。11 是总计划对 12 的阶段依赖，12 的唯一变化仍是自然排序。

<a id="item-10"></a>
## 10　S22 双源快照到训练样本

**起点与改动。** [既有导出](../INTEGRATION.md#cvr-export)有 2,500 行分页及小样本训练。沿用 `recsys-offline` 的 `CvrSnapshotExportJob`、`FrozenAdCvrSamples`、`GenAdCvrSamplesJob`、`SyncAdEventLogJob`、`DataQualityJob`。在 `FrozenAdCvrPostgresTest` 同包新增 `CvrSnapshotParityIT.java` 负责双源物化、故障和 JAR 调用。新增 `scripts/batch2_cvr.py`，按事件原始清单独立生成期望标签和拒绝计数，不调用 Java 归因代码。

1. `freeze`　按 [分片审核](../../../../scripts/check-cvr-shard.sql) 在两个新分片各取只读回执，核对库、schema、审核列及回执摘要。生成 12,000 次合法点击，每 4 次一条转化，训练 8,000、验证 4,000，互斥用户集，至少 3 个类别含验证独有类别。先生成无歧义样本，每次独立请求号。另开脏数据批，避免负例改变黄金分母。
2. 冻结样本钟，例如 UTC 1 月 1 日开始、1 月 11 日切分、1 月 21 日截止，固定列偏移 `+08:00`，horizonSeconds=86400，水位到截止。两段各仅在前 8 日生成点击，转化延迟在 1～3600 秒内。各源写入完成后核实同步水位、补洞和低号迟提交。分开构造 `ad_event`、`ad_event_log` 的 proof.json，绑定来源、窗口、版本、逐行摘要、特征可用时刻、分区连续 `[first,next)`。不得用最大业务 ID 代表连续。
3. 每源新建独占 0700 目录，按 [冻结字段](../INTEGRATION.md#cvr-export) 由外部输入登记 `RECSYS_CVR_EXPORT_DIR`、`RECSYS_CVR_EXPORT_SHA256`、`RECSYS_CVR_SOURCE_ID` 与只读库连接，模式 SYNTHETIC。核对 receipt、snapshot 和预登记的来源行清单，再固定 PIN 传给样本作业。页大小 1、1000、5000 的一致性用小边界批与跨千行批分别验。只有小批跑逐行分页。64 MiB、10 万事件上限和单页 5000 以上各做拒绝测试。
4. `lineage`　按时间、ID 排序，键为 (userId,requestId,adId)。转化仅取最近先行点击且在 `[click,click+horizon)`。同刻由 ID 顺序裁决。一次点击多转化仅取首个合法可见事件。训练段末为 split，验证段末为 cutoff。窗尾超过段末或水位算删失，跨段同键竞争剔除。特征 effectiveAt、availableAt 都不得晚于点击。正常成熟无转化用 converted=0、delay_days=−1、elapsed_days=1。核对样本各列、行顺序和 lineage.jsonl 一一映射。
5. `reject`　单独测试缺片、过期证明、未清补洞、跳位点、重号异文、审核列错、无时刻、源行突变，必须拒绝导出。再测点击前转化、窗尾相等、仅迟到转化、未来特征、跨切分、重复转化，按归因、删失或拒绝原因核对。验证期无正例应在训练准入阻断，不能误报导出失败。

```bash
java -jar "$OFFLINE_JAR" --job=export-cvr-snapshot
java -jar "$OFFLINE_JAR" --job=gen-ad-cvr-samples --ad-event-table="$SOURCE" \
  --cvr-snapshot="$SNAPSHOT" --cvr-snapshot-sha256="$PIN" --cvr-output="$NEW_SAMPLES" --cvr-batch=1000
java -jar "$OFFLINE_JAR" --job=data-quality --cvr-directory="$NEW_SAMPLES"
```

**验收与回退。** 清洁批 15,000 事件，训练 2,000 正、6,000 负，验证 1,000 正、3,000 负。相同源输入同字节重算，双源按业务号归一后样本和血缘差异 0。带来源的 manifest 各自验证，不要求两个文件相等。输出 `source-diff.json` 和拒绝原因表。失败封存问题目录，停下游，修复来源后另批冻结，不能覆盖 .writing 或手工补标签。回归 `recsys-offline / FrozenAdCvrPostgresTest,AdCvrSamplesPostgresTest,SyncAdEventLogPostgresTest`。

<a id="item-11"></a>
## 11　S23 DFM 训练、整包与两个评分宿主

**起点与改动。** [小样本脚本](../../../../scripts/check_local_cvr.py) 的 `IsolatedCvrHostsIT` 使用测试装配、固定候选、MockMvc 和回环 gRPC。正式 `DfmCvrService` 会拒绝 SYNTHETIC。扩展 `scripts/batch2_cvr.py`，在 `recsys-ad-serving` 的该测试同包新增 `CvrScoringProcessIT.java`。复用 `train_dfm.py`、`AdPipeline` 和 `check_cvr_rollout.verify`，测试专属入口只允许合成制品和无获胜者的竞价捕获。不得在主代码中放宽 APPROVED 校验或增加绕过开关。

```bash
(cd recsys-offline/train && python3 -B -m unittest test_train_dfm test_train_uplift)
(cd scripts && python3 -B -m unittest test_cvr_rollout)
python3 -B scripts/check_local_cvr.py --output "$NEW_DIRECTORY" --offline
python3 -B recsys-offline/train/train_dfm.py --samples-dir "$NEW_SAMPLES" --output "$NEW_BUNDLE" \
  --code-revision "$(git rev-parse HEAD)" --min-per-class 100 --max-valid-nll 10 --epochs 8
```

1. `train`　前 3 条先跑旧基线，第 4 条只对 10 的扩展合成批。锁定训练源码、依赖、线程、样本摘要与现有种子 42。上述 100、10、8 是隔离冒烟参数。只用 train 拟合类别词表，验证集未知类别为 0。逐轮核最佳有限 NLL、最佳参数恢复及清单。用固定 logits 独立重算转化损失 `−log(p)−log(λ)+λd` 和未转化损失 `−log(1−p+p·exp(−λt))`，d、t 以天计。无最佳轮、损失超线、空类别、NaN、错列不得导出。
2. `bundle`　同目录固定 model_dfm_cvr.onnx、dfm_cvr_schema.json、dfm_cvr_category_vocab.json 和 manifest.json。核 float dense[N,5]、int64 sparse[N,3] → float pcvr[N,1]。用 1、3、32 条含不同类别的非重复向量，比较 PyTorch、Python ONNX 和 Java 概率，有限且在 [0,1]，逐元素绝对差 ≤1e-5。单独检验外部权重、损坏、词表错配、签名与部署方摘要错误。
3. `hosts`　分别运行独立 JVM 的引擎内评分与引擎 → 远端 ad-serving 评分。按宿主记录 PID、包、模式与端口。测试类路径中装配现有合成模型验证器，走实际候选打分和竞价入参，保持无扣费。每模式关 → 开 → 关各 100 个固定请求，每请求 2 个候选。用同进程前后计数差，进程重启重建基线。`recsys_ad_cvr_candidate_total`、`recsys_ad_uplift_candidate_total` 各增 200，关闭态来源 rank/default，开启态 supplier、bundle 与实际 dfm 一致，关闭后恢复旧分。collection 与 uplift 均关。不能把 sandbox 的计数算进 search。
4. `reject-online`　另用正式装配加载同一合成包，必须无法就绪。零候选、混版、启用态回退、计数重置、错供应进程均不得判 PASS。`check_cvr_rollout.py` 的启用态 CLI 要求获批包，合成分支沿用测试脚本内部 verify。生产装配正例留待 Q1/Q4 独立受权。

**验收与回退。** 输出 `train-summary.json`、`probe-diff.json`、六段计数差及实际竞价输入差异，训练样本、制品与候选结果可贯穿。按类别报 NLL、样本数、均值与校准，区分最终 pCVR 与观察窗内转化概率，不能用构造比例证明模型质量。无获胜者时曝光、预占、收费增量全零。异常先关评分，恢复原头和整包，重新跑关闭态及混版拒绝。

<a id="item-12"></a>
## 12　S24 预登记、可见分母与独立统计

**起点与改动。** [既有单次读数](../INTEGRATION.md#verified-experiment) 已对四个冻结文件校验。复用 `recsys-offline` 的 `VerifiedExperimentJob`、`FrozenFeedback`、`AbEvidenceJob`、`AbStats`。新增 `scripts/batch2_experiment.py`，一部分只核对 [15](INTEGRATION.md#item-15) 的隔离交付和 [20](INTEGRATION.md#item-20) 的版本，另一部分从独立生成的 SANDBOX 文件复算统计。新增 `ExperimentLineageIT.java` 测真实来源混入和不完整台账。

**两种证据严格分开。** 本人来源是 `ISOLATED`，当前作业只认 `SANDBOX` 或带独立批准的 `VERIFIED_VISIBLE`。不得改写 15 的来源字段来驱动作业。隔离实链在原来源下按运行号逐条做旁路核对，按请求 → 分配与成员 → 实际排序与模型 → 交付号 → 合格可见 → 合法点击还原分母。无法获得真实请求、实际模型或版本时明确报缺，不能根据当前配置反填。统计计算在独立生成的 SANDBOX 样本上做。两组证据分别签出，不证明正式来源端到端已通。若将来要让原生 ISOLATED 进入统计作业，另做版本化契约审查，默认拒绝不变。

1. `register`　在 A/A 前冻结 design.json，固定范围、数据、政策、原有层摘要、模型与构建、两期版本、起止、点击窗、水位、功效、保护线。以现有 `VerifiedExperimentJobTest` 的构造为基准，每期 400 人、各臂 200，同样本比例 50%，基线 0.25、绝对 MDE 0.15、双侧 α=0.05、功效 0.8、设计效应 1、比例检验 0.01、等效界 ±0.12。仅适用于这套真值。A/A 两臂 v1 和 placebo 都请求 v1、实际 rule。A/B 为 v1 和 onnx。A/A 结束加成熟窗不得侵入 A/B。
2. `seal`　分别生成 aa.json、ab.json，按 `FrozenFeedback.Snapshot` 固定可见、动作、特征和顺序。trial.json 绑定前三者摘要、封存时刻、每期完整请求数、实际成员、部署摘要及共同有效区间。记录失败、无曝光请求与重复请求。重复号异文直接拒绝，合格可见必须恰好属于一个成功请求，每期的交付号和曝光号不可复用。水位 ≥ 期末 + 点击窗且补洞完成。
3. `independent`　首请求按 (时间,请求号) 归分配组，首合格可见按 (时间,曝光号) 归分析组。分别算两种比例偏差和跨组率。实际回退仍留在原组。点击需同人、同物、同臂、已验证且在 `[visible,visible+horizon)` 及水位前，每曝光最多 1 次。15 的点击先到若早于合格可见，按统计窗单列，不把行为接受数当统计点击数。
4. `guard`　分别注入错成员、少一个失败请求、过期心跳、超回退、跨组、相同曝光跨期、未成熟、零方差、零基线、功效不足、配比偏差和保护线超标。非法输入无报告，业务阻断检查 blockers 和 WITHHELD。未成熟不能显示临时差值。零基线相对提升为空。等效要求 A/A 的 p≥α 且整个区间严格在界内。旧 ab-evidence 保持 DIAGNOSTIC_ONLY。

**独立计算。** 设各用户合格曝光数 nᵢ、点击曝光数 yᵢ，每臂 m 人。原始 CTR 为 Σyᵢ/Σnᵢ，方差为 `m/(m−1) × Σ(yᵢ−CTR·nᵢ)²/(Σnᵢ)²`。两组相减，方差相加计算双侧区间。CUPED 只对有成熟历史的用户合并拟合，用历史 CTR 与 `yᵢ−合并CTR·nᵢ` 的协方差除以历史 CTR 方差求 θ，逐人从分子扣 `θ(xᵢ−x̄)`，缺失者保留原分子。覆盖按曝光加权。分列原始和调整值。按计划试验占比 r、基线 a、b=a+MDE，需求总量为 `(z₁₋α/₂+z功效)²·[a(1−a)/(1−r)+b(1−b)/r]·设计效应/MDE²`。分别乘臂占比向上取整，再与每臂最少人数取大。

```bash
mvn -B -pl recsys-offline -am test -Dsurefire.failIfNoSpecifiedTests=false \
  -Dtest=VerifiedExperimentJobTest -Dexperiment.test.export="$NEW_TRIAL_DIR"
java -jar "$OFFLINE_JAR" --job=verified-experiment --trial-dir="$NEW_TRIAL_DIR" --trial-sha256="$TRIAL_SHA"
```

**验收与回退。** 固定黄金批 A/A 0.25 对 0.25，A/B 0.25 对 0.50，差 0.25，1 次实际回退，原始区间约 [0.1581,0.3419]。逐人计数完全一致，点估计误差 ≤1e-9，正态近似区间端点误差 ≤1e-5。重跑报告字节一致，`ISOLATED_ONLY / WITHHELD`。输出两套 `lineage-diff.json`、`stats-diff.json`。异常停新读数和发布，以 20 的新版本回滚，保留原臂、原报告和未成熟记录，不临时改窗。

<a id="item-23"></a>
## 23　Uplift 独立随机机会与费用

**起点与改动。** [用户级试验](../INTEGRATION.md#randomized-trial)已有稳定分组与评价，需把真实隔离机会、结果接收及结算接在一起。复用 `recsys-ad` 的 `TrialAssignmentService`、`TrialEvaluation`、`PilotDeliveryService`、`UpliftService`，`recsys-advertiser` 的 `ConversionInboxController`。新增 `recsys-ad-serving` 的 `TrialWireIT.java` 和 `scripts/batch2_uplift.py`，结果生成器在分配前冻结潜在结果与噪声，不能读取曝光、扣款或按模型输出来决定标签。

**实链前置。** `scoring`　按 [18 的装配](RECOVERY.md#item-18) 准备投放库，同库只核对 ad-trial/V001 的版本、表和摘要，不重复建表。在本轮唯一投放写者上开 `recsys.ad.pilot.trials=true`、`AD_UPLIFT_SCORING_ENABLED=true`。配置 `recsys.ad.uplift.model-path`、`schema-path` 指向隔离的 ONNX 和 tarnet_ipw 描述文件。核对 [UpliftService](../../../../recsys-ad/src/main/java/com/recsys/ad/UpliftService.java) 的就绪状态、运行时 modelSha 与登记的字节摘要。用独立校验用户走 `pilotCandidates` 的 trial 路径，逐候选对照 mu0、mu1、差值和最终报价的评分，验证一个合法机会确实入组。预检用不同试验号，不污染下方样本。缺模型、评分关闭、摘要不符各跑一次，须回到自然内容并记录 UNKNOWN，不得新增分配或预占。只开放试点标准竞价入口，关闭旧流量与 `AD_UPLIFT_COLLECTION_ENABLED`，阻断会使用同一评分开关的常规增量出价路径。

1. `assign`　登记单广告主、试验号、来源、目标、独立结果源、模型摘要、随机盐、起止、成熟窗、最小样本与比例容差。拟用 4,000 名合成用户，每人 3 个机会，分配及验证比例各 5000 bps，验证每臂至少 200，比例容差 500 bps。冻结用户清单后不可为了配比挑用户。机会数不得代替人数。
2. 最终机会确定、任何预占前按 scope+trial+subject 唯一入组。原机会 ID 去重，首次评分和观察起点不变。训练与验证独立散列。投放事务重查资格。测试同人并发、跨日、原号异文、写前中断和提交后断线。CONTROL、UNKNOWN、缺评分不展示、不补投、不预占、不计费。未知单列，只有原号查清才可推进。
3. `observe`　独立模拟合作方经双向 TLS 调用 `PUT /api/partners/v1/trial-results/{id}`，使用 [Outcome](../../../../recsys-ad-common/src/main/java/com/recsys/common/ad/pilot/PilotConversions.java) 的 `trial, subjectRef, objective, positive, occurredAt, watermarkAt, evidenceSha`。两臂均交显式结果。阳性发生在 `[firstMs,matureMs)`，阴性时间为 null，均须 `matureMs ≤ watermarkAt ≤ 库当前时间`。成功返回 204。断响应先核独立接收记录，必要时原证书、原 UUID、同一请求体重放并核对唯一行，不能借用转化接口的 GET。加无证书、错组织、重号、同号异义、错来源、缺阴性、过早水位。停新分配、排空旧资格后再读数。
4. `estimate`　按 `TrialEvaluationTest` 另设精确算术对照。1,600 名验证用户分高低分层，每层每臂 400。两层控制各 150 阳性，高低投放分别 300、100。按首次评分降序，`zᵢ=Yᵢ·(Tᵢ/p−(1−Tᵢ)/(1−p))`，增量为均值，横轴累计人数占比、纵轴累计 z/总人数，同分整体梯形积分得 AUUC，Qini=AUUC−增量/2。按用户整组固定种子重抽 400 次报 2.5% 和 97.5% 分位，独立复核保留抽样索引或比较同种子复算。期望费用为验证集实际费用/(p×验证人数)，增量非正不报单位增量成本。

**验收与回退。** 精确对照增量 0.125，分段 0.375、−0.125，AUUC 0.125、Qini 0.0625，80,000 微元费用时单位增量 800 微元。零效应组两层两臂都为 150，增量与 Qini 为 0。4,000 人实链按实际分配独立重算，不套用上述精确比例。漏结果、任一验证臂无阳性、未结、对照活动、概率超 500～9500 bps 或超 50,000 人都不得出估计。输出 `assignment-diff.json`、`lift.json` 和控制组零活动证明。停新机会、停增量参与、保留原资格结清及结果回查。真实采集、影子评分、增量竞价分别待批。回归 `recsys-ad,recsys-ad-serving / TrialEvaluationTest,TrialAssignmentPostgresTest,PilotDeliveryPostgresTest,PilotTradeLoopbackPostgresTest` 和 `recsys-advertiser / PartnerMutualTlsTest`。
