# 验收、发布与恢复手册

[实施顺序和逐项判据](PLAN.md) · [决策条件](DECISIONS.md) · [契约](CONTRACTS.md) · [页面状态](CONSOLE.md)

以下是实施时的操作设计。**本文未执行目标环境变更，未对新功能给出通过结论。** 现有测试仅覆盖已有行为。新增实现先写会失败的反例，再使其通过，最后验证旧协议和开关关闭状态。

## 1　每项开始前

1. 固定目标提交、已部署镜像摘要、用户可达入口、宿主模式、数据/特征/模型版本、活动配置来源、Nacos 接流成员与真实入口。基线与工作区输入不同单独记录。禁止采集凭据或原始用户材料。
2. 区分独占合成环境、经批准的目标验证环境、正式环境。用隔离库、主题、组、缓存前缀、账户、浏览器身份和备份恢复目标。既有 `scripts/dev-local.sh check live` 只用于已经配置的本机栈；核对应用集合与只读路由，不表示算法可用。
3. 先定义成功分母和停止条件。功能及确定性数据能用真值判断；延迟、吞吐、模型收益、收费与恢复目标按 Q1～Q8 审批，不填任意百分数。至少留一例正常、边界、依赖中断、恢复、撤权或异步重放中的适用反例。
4. 变更接口先冻结请求、返回、可见权限、错误语义与兼容样例。变更数据先对照 schema、锁时间和旧读兼容，准备备份与反向映射。使用最近一次可恢复版本演练，不直接覆盖在线表或重置卷。

## 2　现有检查入口

在仓库根目录、隔离构建目录、JDK 21、Maven 与 Docker 可用时执行。核对 POM、子模块和必要本地依赖。前端按 [console-ci](../../../.github/workflows/console-ci.yml) 的 Node 与浏览器版本。串行使用同一 target，禁止不同构建互相覆盖报告。以下命令分组执行，不能直接作为生产脚本。

**仓库级检查。** 保留 [CI](../../../.github/workflows/ci.yml) 现有 job、浏览器和扫描。源码检查模型为空会跳过，另需执行 09 设计的目标制品检查。

```sh
mvn -B -e clean verify
bash scripts/check_onnx_selfcontained.sh
python3 scripts/verify_contracts.py
python3 scripts/test_persistence_boundaries.py
python3 scripts/check_persistence_boundaries.py
python3 scripts/test_error_codes.py
python3 scripts/generate_error_codes.py --check
python3 scripts/check_public_errors.py
python3 scripts/test_runtime_config.py
```

**数据、反馈与模型专项。** 检查每个选定 suite 都产生了本轮 XML。`failIfNoSpecifiedTests=false` 只处理没有匹配测试的依赖模块，不能放过目标类缺失或选定方法跳过。

```sh
mvn -B -am -pl recsys-offline,recsys-rec-engine,recsys-feature,recsys-recall,recsys-rank test \
  -Dsurefire.failIfNoSpecifiedTests=false \
  -Dtest=ImportBehaviorPostgresTest,BuildFeaturesPostgresTest,PositiveFeedbackPostgresTest,IdfPublishingPostgresTest,BackfillEmbeddingPostgresTest,UserEmbeddingPostgresTest,ImportR9EmbeddingsPostgresTest,VectorRecallPostgresTest,R9RecallPostgresTest,RankEvidenceTest,RecallInputsPostgresTest,BanditStatsPostgresTest,FeatureReadRedisTest,DataQualityPostgresTest,RecCacheRedisTest
bash scripts/test-recall-matrix.sh
```

容量矩阵只覆盖执行器。另按 [长窗原命令](../runtime-correctness/RECALL_WINDOWS.md) 分开运行 `RecallCapacityProbe#capacity+controls`、`RecallWindowProbe#window` 的 db 与 replica 组，保留首次启动和真空集。DB 组与固定候选副本组不能互推吞吐。

**实验和资金专项。** 已准备独立 Python 训练环境和受信制品后执行。实际 DFM 训练、非空探针与宿主脚本按 [CVR 验收](../runtime-correctness/CVR_RESULT.md)，核实每一项必需的参数和输入摘要。

```sh
mvn -B -am -pl recsys-offline,recsys-rec-engine,recsys-ad test \
  -Dsurefire.failIfNoSpecifiedTests=false \
  -Dtest=FrozenAdCvrPostgresTest,SearchAdsCvrTest,AbEvidenceTest,AbStatsTest,ExperimentVersionPostgresTest,ExperimentReportBindingTest,UpliftAssignmentServiceTest,UpliftSamplesPostgresTest
(cd recsys-offline/train && python3 -B -m unittest test_train_dfm test_train_uplift)
(cd scripts && python3 -B -m unittest test_cvr_rollout test_recovery_evidence)
bash scripts/test-recovery-matrix.sh
```

[恢复矩阵](../../../scripts/test-recovery-matrix.sh) 不带参数仅跑隔离组件。实际恢复后另将受控快照交给 `python3 scripts/recovery_evidence.py "$ISOLATED_RECOVERY_JSON"`。校验器不执行备份或切换。行为、流式、资金、目录、浏览器各域保留现有专门测试。真实授权场景按 [目录联调](../console-renewal/CATALOG.md)、[观测](../../../recsys-console/src/main/resources/db/observation/README.md) 和 [实验版本](../console-renewal/EXPERIMENT.md) 执行。

**前端专项。** 在干净副本准备依赖，分开默认与扩展构建；涉及新提案时增加单独的契约检查，不替换既有 17 个操作的检查。

```sh
cd console
npm ci
npm run check:tokens
npm run lint
npm run typecheck
npm run test:run
npm run build
npx playwright install chromium
npm run test:e2e -- --workers=2
npm run test:e2e:extensions -- --workers=2
npm run test:performance
```

上述浏览器测试与 `scripts/test-natural-exposure.py`、`test-feed-exposure.py`、`test-sandbox-exposure.py`、`test-click-conversion-ui.py`、`test-sandbox-reconciliation.py` 的隔离宿主分别核对。`scripts/test-runtime-flow.py --local-demo` 会留下合成行为，不能对未授权库运行，也不证明 OIDC 或可靠消费。15 的真实同批验收需新增无拦截脚本。

## 3　实施时新增的验收组

下表是**待补测试设计**。逐项验收还须通过对应详细设计中的断言，表中范围表示相关测试的交集。每项登记与上次同口径的变化和首个失败，不用多次重试中的最好结果代替。

|编号|隔离输入与故障|要核对的业务结果|
|---|---|---|
|01、02、04、09、46|有包、空包、错词表、错宿主、部分实例旧版和 XML 残留|预期缺件必须被拦截。目标实例用固定候选实际推理，策略、版本与参考分相符。停在影子时无正式副作用|
|03、05、06、25、33、47|断批、坏行、跨时间修订、全默认特征、错向量空间和删除恢复|同一快照可复算，坏代不发布，在线离线有效输入逐维一致，评分和点击不互相替代|
|07、24、31、34|时间新但 ID 小的行为、同刻、低分、点击后迟写、全看完与全屏蔽|近期种子稳定，已可见且有替代物时不重复，纯曝光不算已看，硬屏蔽零漏出，历史号不追加效果|
|08、29|冷启、缓存过期、慢 PG/Redis、外部等待、广告池满和并行离线作业|分组记录 600 次引擎窗口的满额数，再单测整栈吞吐、P95/P99、超时、拒绝和停压恢复。合法空池与故障分开|
|10、11、23、37|点击前转化、标签不成熟、训练验证交叉、空臂、同人重复机会、分配写失败与响应丢失、错头、无最佳模型|错误批次不能导出，校准和分段结果可复算，保留真实效果不足结论。对照及分配未知机会的投放、预占和收费增量为零|
|12、20、26～28|A/A、同号重投、跨桶、名义 ONNX 实际规则、断心跳、诊断历史|分子分母逐号相符，回退保留原臂，诊断不进入正式实验。历史按原版本读取，缺证据不能晋级|
|13、16、17、22、30|投影完成确认丢失、回执版本与资格不符、分片中断、重放乱序、版本墓碑、Redis 重建和 checkpoint 恢复|错版回执不新增有效事件。事实、事件、投影与分区下一位点一致，同一时刻只有一个有效执行者。RTO/RPO 按源留证|
|14、15、19、21|真实 OIDC 两组织、过期、撤权、来源失联、体验暂停与备份恢复|同一浏览器批次能追溯交付、可见、点击和投影，拒绝时不返回受限数据，未授权写和停收后新增发送为零，已删除记录不恢复|
|18、42、44、45|跨日、并发最后额度、同单异号、预占后中断、先转化后曝光、渠道丢确认、退款重放|混排剔除不扣费，每个资格最多一笔原始收费，账单守恒，无跨广告主写入、双计和超退|
|32、43|两个执行器并发、旧租约迟交、取消、同输入重跑和过期模拟|单一有效结果版本，无未完成上游触发下游。模拟不改变在线账务、训练和频控|
|35、36、38～41|乱序会话、身份切换、误导理由、中文组合输入、同音、长尾、上传取消与超时|理由有可披露来源，排序与人工真值对照，旧响应不覆盖新词，图片按时清理，文字路径仍可用|
|48|越权引用、无证据、来源冲突、诱导执行、模型不可用|每项事实可回到有权证据，无未授权调用和外发。无依据拒绝断言，人工诊断仍可用|

## 4　发布、观察与停止

1. **兼容验证。** 新开关全关，验证老客户端、旧模型目录、既有演示、旧消息和报表仍可读。新增版本须分别验证旧写新读和新写旧读，旧端不能安全解释的语义在摘除之前禁止发布。真实身份、数据或资金路径不得靠关闭鉴权兼容。
2. **影子计算。** 只比较输出、资源与记录完整性，禁止正式写入。核对各实例版本、实际接流集合和来源隔离；确认限额、故障告警、审计与唯一回退负责人。控制台先发布兼容读，后按能力逐域开命令，最后才是获准采样。
3. **受控试点。** 先限定获准组织、场景、主体或广告主。一轮只变一个关键变量。启动前写明观察窗、最小有效样本、阈值、停止操作和负责人。覆盖缓存周期、归因成熟期和适用的跨日或恢复场景。样本不足保持原范围，不自动扩大。
4. **立即停止相关新流量。** 任一未授权读写、硬屏蔽漏出、生产与演示混流、重复收费、账务约束破坏、未知来源或不受控采集均立即停止。模型回退、延迟、错误、积压、缺证据、业务退化超过已批阈值时停止扩容。缺阈值或无可靠分母不能扩大。
5. **恢复。** 先停新增入口与签发，再核对执行者租约和所有未决命令。保留原号查询、必要接收、到期释放、投影、补发、对账和删除。配置、镜像、特征与数据回退分别处理。恢复后复查版本、活跃实例、记录缺口、余额、删除与撤权。重开前在相同输入上复跑失败场景与相关上下游。
6. **归档。** 代码合并、CI 通过、实际部署、真实数据验收和正式授权分别登记。未执行、已跳过、受阻、实测失败和通过分别记录。重跑必须区分首次结果与修正后结果。

<a id="record"></a>

## 5　单项交付记录字段

沿用原专项结果与唯一进度记录，以下是实施时填写的字段，不新建重复状态系统。

|字段|最少内容|
|---|---|
|工作项与范围|编号、实际负责人、批准范围、环境、运行号、时间窗、排除项|
|可复现输入|提交、镜像、配置和成员集合、宿主模式、数据快照、模型/特征版本、迁移版本、批准引用|
|验证结果|命令、断言、分母、预期、实际、跳过原因、第一次失败、修正与复测、受控证据引用|
|业务一致性|按原号核对事实、事件、投影、金额、控制状态与缺口；敏感对象仅留受限引用|
|停止与恢复|停止时刻、保留的在途义务、回切版本、恢复时间/恢复点、复删与撤权结果、残余风险|
|结论|代码、隔离、目标环境、发布四栏分别判定，给出下一步和仍阻断的条件|

<a id="batch-1-checks"></a>

## 6　第一批分组验收

[设计与实施入口](PLAN.md#batch-1)。本节是未来实施的验证清单，不是本轮代码测试报告。先在独占目录保存基线版本、配置、原始失败和运行指令，再改最小代码。未安装所需环境或跳过用例写“未验证”。不使用线上样本、真实付费接口、共享库或共享消息主题。

### 现有起跑用例

以下为现有测试名，按涉及的模块选择。新增反例在下一表具名，实施时另行加入命令，检查每个目标类和方法的本次 Surefire XML。JVM 训练制品、负载与真实回环不由这些命令替代。

```sh
python3 -B scripts/verify_contracts.py
mvn -B -am -pl recsys-offline,recsys-streaming test -Dsurefire.failIfNoSpecifiedTests=false \
  -Dtest=SampleGenerationPostgresTest,PositiveFeedbackPostgresTest,FeatureWireTest,FrozenFeedbackTest,AbEvidenceTest,VerifiedExperimentJobTest,ObjectiveSamplesJobTest
mvn -B -am -pl recsys-rec-engine,recsys-ad-serving,recsys-behavior test -Dsurefire.failIfNoSpecifiedTests=false \
  -Dtest=DebugDecisionControllerTest,RecallDecisionControllerTest,RankEvidenceTest,AdLaneTest,FeedDeliveryPostgresTest,SandboxDeliveryGrpcTest,CandidateFlightsTest,RecCacheRedisTest,FeedbackGenerationTest
mvn -B -am -pl recsys-offline,recsys-console,recsys-rank,recsys-feature test -Dsurefire.failIfNoSpecifiedTests=false \
  -Dtest=DagJobRedisTest,JobRunPostgresTest,OfflineJobHandlerTest,ReleaseQualityPostgresTest,FeatureParityJobTest,JobConsolePostgresTest,ModelRegistryPostgresTest,ServingBundleTest,FeatureReadRedisTest,ObservationPostgresTest
```

|项|新增或扩展的验收载体|必须留下的证据及停止条件|
|---|---|---|
|25|`test_feedback_contract.py`、Java/PG 和 Flink 对照|固件行级差异、清单和训练入口拒绝表。标签误用或未来特征进入任一分区即停|
|26|`FrozenFeedbackParityTest`、绑定 CSV 及页面解析|同批总数、分臂计数、归因、排除及剔除原因对齐，未成熟 CTR 非空即停|
|27|`DiagnosticIsolationIT`、`decision-isolation.spec.ts`|隔离前后业务状态差为零、明确拒绝未声明请求，迟到结果也不产生写入|
|28|`DecisionBatchTest`、真实模型和索引逐项回放|记录准入白名单、有效正例、失败原因、输入和实际执行摘要。未装载不冒充通过|
|29|`AdDeadlineIT`、沙箱 PG 与回环 gRPC|候选拒绝、提交后未知、终态对账分开。遗漏自然结果或重复预占即停|
|31|`CandidateMultiInstanceIT`、代号与回源锁存器|稳定代多副本的计算和交付次数分开，换代后错误复用、硬屏蔽漏出即停|
|32|`PipelineCatalogTest`、四图、两进程持久恢复|逐作业列输入、输出和恢复点，双执行者只能有一个可见输出，无隐式清场|
|33|`ReleaseQualityPostgresTest`、质量过期与恢复|阈值两侧、错代、旧报告迟到、告警序列和重新核验结果。缺证据不得晋级|
|37|`test_train_objectives.py` 和 [实包双端测试](PRODUCT.md#objectives)|逐头留出报告、参数选择摘要、退化拒绝记录。未通过也保留原始误差|
|47|`FeatureGenerationIT`、黄金样本与 Redis 实际读取|同代全量与增量、缺失掩码和墓碑，回切后不能复活已删除实体|
|46|`IsolatedReleaseIT`、独立实例与注册库|每成员实际摘要和版本、目录回执、切前后 epoch、未知状态回查及前版回切|
|48|`DiagnosticEventEvidenceTest`、`ObservationPostgresTest`、浏览器|时间窗判定、权限边界、受控引用、缺口与拒绝结论，外发和业务写均为零|

<a id="batch-load"></a>

### 29、31　混合负载和故障实验

**固定输入。** 复用 08 的自然候选 600 次窗口作为回归。新增独立驱动 `scripts/check_isolated_feed_load.py`，只允许本机回环地址、合成数据和已核对的独占依赖。每轮记录提交、JDK/CPU/内存、实例数、DB 与 Redis 连接上限、负载种子、冷启动时刻和实际请求数。不改变原时限或用平均数抵消长尾。建议的下列负载仅用于隔离对照，不代表 Q2 预算。

1. **先对照。** 每种模式跑一次进程冷启，再预热 60 秒。直读 PG 和独占 Redis 副本分别测，进程内与 gRPC 分开，同样配置先测基线再测候选。单独记录自然、纯广告候选、沙箱混排和作业背景负载。禁止对旧收费入口施压。
2. **逐级施压。** 固定并发 1、8、32，另用开环 10、30、60 请求/秒，驱动最多 64 在途。每级 120 秒、重复 3 轮，记录计划到达、实际发送、驱动丢弃、接收、完成和超时。按固定种子给 70% 普通推荐、20% 沙箱混排、10% 冷启或查询；在普通推荐内另做均匀分布和 80% 集中单主体两组。每个写场景使用独立操作号，故障重投只复用原号。
3. **单故障及组合。** 在稳定级第 30 秒分别注入 15 秒慢 SQL、短连接池、Redis 失联、gRPC 中断、热点同时失效、在途点击换代，再组合离线构建与热点失效。确认注入确实到达目标层。另用锁存器验证 29 取消、31 迟写，不能靠随机压测证明竞态。故障一旦影响非独占资源、生成真实写入、突破连接上限或泄漏交付，立即停止。
4. **判定。** 每组分别报成功和全量的 P50/P95/P99、吞吐、错误/拒绝/超时、排队/取连接耗时、广告降级时自然交付完整率、单代计算次数、业务效果和资源峰值。超时样本单列，公布分母和时间上界。驱动丢弃或采样不全不得声称达到目标。固定充足目录下纯广告故障不能改变自然序列、重复预占为零，峰值不越配置，停压后在最长 I/O 截止加排空预算内占位归零，核对前后连接、任务及回执。若尾延迟回退或发生饥饿，保留失败轮次和配置，停在试验状态。没有 Q2、Q5 时不报正式容量达标。

### 联合交付边界

按[控制台用例](CONSOLE.md#batch-1-ui)保留原默认构建、旧隔离构建和新扩展构建。`console/playwright.extensions.config.ts` 内写死扩展开关，实施时单独增加测试配置或显式测试分支，不能只在 shell 外层设置变量就宣称触发。浏览器 mock、独占授权、服务端真实数据库和端到端证据逐栏记录。跨任务完成后复跑本手册第 2 节适用的全仓、恢复、制品和前端门槛。所有新增数据源纳入恢复清单，验证前不得把旧演练写成新表已恢复。
