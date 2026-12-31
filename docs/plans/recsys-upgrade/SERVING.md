# 算法装载、数据和容量设计 · 01～09

[实施顺序](PLAN.md) · [接口与数据约定](CONTRACTS.md) · [界面](CONSOLE.md) · [验证手册](VERIFICATION.md)

先从干净提交和隔离数据集复现。以 `datasetId → featureVersion/vectorVersion → bundleId → instanceRevision → served` 关联同一发布。所有发布指针只在完整性检查后切换，服务进程就绪、算法可选和实际出分分别验证。原始入口见 [引擎配置](../../../recsys-rec-engine/src/main/resources/application.yml)、[离线作业](../../../recsys-offline/src/main/java/com/recsys/offline) 和 [训练脚本](../../../recsys-offline/train)。文件均按所属模块标出，拟新增文件以“新增”标识。

<a id="item-01"></a>

## 01 ONNX 真实执行

**落点。** 修改 [OnnxRankService](../../../recsys-rank/src/main/java/com/recsys/rank/OnnxRankService.java)、同包 `RankProperties.java`、`RankRouter.java`、引擎 `ModelReadinessHealthIndicator.java` 和实验版本准入。当前 ONNX Bean 只随全局 onnx 或隔离证据创建，单独改变分桶参数不能保证加载。其他按全局条件创建的深度模型按相同原则逐项适配。

**流程。** 由发布清单显式列出需常驻的策略。启动时先验特征顺序、模型输入名、维度和输出有限性，再执行固定探针，登记各策略 `READY / ABSENT / INVALID / WARMING`。全局必需策略失败阻断该实例接流，可选策略不可用时只阻断选入新实验。实验候选版本必须与接流成员逐一匹配，不能依赖配置热刷新自动创建 Bean。保留 `v1` 无模型启动。把诊断证据采集和模型激活分离，不为加载而扩大采集。

**验收与回退。** 用 `RankEvidenceTest` 增加全局 v1 + ONNX 实验臂、无证据采集场景。两件特征已知且应不同分的候选必须与参考分一致，每个目标实例的探针都返回 `served=onnx` 和目标摘要。另测模型缺失、错维、非有限值、空结果，明确回退原因。先令新分组停止入流，再回到已验证的 v1 配置，保留旧臂归属。

<a id="item-02"></a>

## 02 模型包随版本交付

**落点。** [Dockerfile](../../../docker/Dockerfile)、[Compose](../../../docker/docker-compose.yml)、`scripts/check-runtime-config.py`、排序/召回/广告模型加载器，新增 `scripts/verify-serving-bundle.py` 和版本化清单定义。保持 `*.onnx` 忽略策略。模型来源由 Q1 核定。

**流程。** 按宿主生成 [制品清单](CONTRACTS.md#bundle)，区分引擎、进程内广告、独立 ad-serving。训练输出先写不可变新目录，逐文件核验后再发布目录引用。部署固定摘要并以只读目录挂载，加载器显式适配文件路径和受信任 classpath，拒绝越界路径及因缺件而跨来源拼包。检查最终 fat JAR 内嵌依赖、实际卷、运行用户可读性和加载后的摘要。启动日志仅记策略与版本。切换前保留上一完整目录、镜像和清单。

**验收与回退。** 两个干净构建使用同一固定包，逐项核对文件摘要和预测，不要求镜像时间戳相同。删除词表、换错 schema、损坏文件、错误宿主和不可读挂载均能拒绝对应发布。回退固定旧镜像和整套挂载，重启后复查全实例。

<a id="item-03"></a>

## 03 语义向量回填

**落点。** `recsys-embedding` 中 `LocalBgeEmbeddingClient.java` 与 `GeminiEmbeddingClient.java`，`BackfillEmbeddingJob.java`、`UserEmbeddingJob.java`、`EmbeddingMapper.xml`、`VectorRecaller.java`、`SemanticRecaller.java`。本机 Docker 默认 provider 为 none。选择本地获准模型，外部向量化需另核对数据出域。

**流程。** 先冻结可检索物品及合格反馈集合。新增派生库版本表 `item_vector_v2`、`user_vector_v2`，以范围、编码空间、版本和对象为主键，保存 768 维向量、输入摘要和更新时间。每个发布版本使用隔离索引或分区。规范化输入、截断规则、模型和池化共同决定空间标识。按稳定 ID 分页，按输入摘要续跑，先物品再用户。检查非零有限向量、维度、孤儿行与 HNSW 查询计划。在线查询、用户画像、物品必须同空间同版；广告旧 `ad_embedding` 独立核对，不假定已同步。

**验收与回退。** 分别报告有效物品/合格物品、有效用户/有足量历史用户，分母空显示未知。用固定近邻、缺历史新用户、配额用尽后续跑和删除传播验证。运行 `BackfillEmbeddingPostgresTest`、`UserEmbeddingPostgresTest`、`VectorRecallPostgresTest`。失败保留旧版本读，禁止把未完成批次补入旧表。

<a id="item-04"></a>

## 04 双塔、MIND、LightGCN、TIGER

**落点。** `train_two_tower.py / train_mind.py / train_lightgcn.py / train_rqvae.py / train_tiger.py`，`ImportTowerJob.java`、`ImportR9EmbeddingsJob.java`、`ImportSemanticIdJob.java` 和 [召回实现](../../../recsys-recall/src/main/java/com/recsys/recall/channel)。

|通道|必须成组验证的输入|可击穿错误的样本|
|---|---|---|
|TWO_TOWER|用户塔 ONNX、桶数、tower_schema、匹配的物品向量|固定用户桶和两个预知内积，缺一侧禁用本路|
|MULTI_INTEREST|mind_user、词表、兴趣数、历史截断和 MIND 物品向量|两类兴趣用户、全 OOV、空历史、重复候选|
|GRAPH|LightGCN schema 与同版用户和物品向量|真实邻接样例、孤立用户、版本不匹配，图路无独立 ONNX 要求|
|GENERATIVE / TIGER|先生成语义码与反向索引，再验 TIGER 序列输入、词表、解码宽度和模型|同码多物品、非法码、未命中、超预算终止|

**流程。** R9 三份 CSV 沿用同版本单事务校验。双塔与语义码的单版存储先增加带 `datasetId + modelVersion` 的并行表和 Mapper 查询，离线导入到新代，禁止分开切塔与索引。按可用历史分层选样，逐路开诊断，再合并去重，核对每路原始、独有和最终入选数。

**验收与回退。** `ImportR9EmbeddingsPostgresTest`、`R9RecallPostgresTest` 与实际包同跑，每条可用路在预期命中样本上至少一个正确候选。故意混版仅隔离受影响路，失败退上一整组版本，保留其余路。

<a id="item-05"></a>

## 05 特征与召回索引

**落点。** `BuildFeaturesJob.java`、`ItemCfJob.java`、`UserCfJob.java`、`SwingJob.java`、`HotJob.java`、`IdfJob.java`、`BanditStatsJob.java`，`RedisKeys.java`、`RedisFeatureService.java` 与各召回读取器。

**流程。** 冻结训练分界，评分输入供 build-features，交互正例分别供 CF、Swing、热度，标题快照供 IDF，Bandit 使用已归因曝光及结果。新增 `rec:{scope}:{generation}:<逻辑键>` 前缀，保留 feat:user、feat:item、i2i、u2u、swing、recall:hot、idf:terms/lexemes/doc-count、bandit:model 的既有载荷。这里花括号表示占位符。每类写入返回行数、拒绝数、有效期和摘要。全部必要类通过后用版本条件更新单一清单，读请求固定一代，旧消费者仍读原键。失效按代异步清理，不扫描删除在线键。

**验收与回退。** 用 `BuildFeaturesPostgresTest`、`IdfPublishingPostgresTest`、`BanditStatsPostgresTest` 核对离线与实时同输入逐维一致，预期不同的候选不是全默认值。中断一个分区时不切指针，故障时回旧代或规则，空热度保留受控 DB 兜底。

<a id="item-06"></a>

## 06 训练行为补齐

**落点。** `ImportItemsJob.java`、[ImportBehaviorJob](../../../recsys-offline/src/main/java/com/recsys/offline/ImportBehaviorJob.java)、`FeatureStatsMapper.xml`、`GenSamplesImprJob.java`、`AsOfFeatureBuilder.java`。现有导入先删除指定场景，build-features 只统计 RATING。不能在共享库盲跑完整 DAG。

**流程。** 在独占数据集先做只读预检，核对 ratings.csv 授权、格式、版本、行数、ID 引用、时间单位和重复。新增 `DatasetImportJob.java`，分批写暂存区，记录 `datasetId/sourceKind/schemaVersion/cutoff/inputDigest/status`。相同摘要重复导入复用结果，坏行进入有限错误清单，核对成功后发布不可变数据集。演示和真实训练分区隔离。无评分来源时保留点击标签并走曝光训练分支，不能将点击伪造成高评分或将未成熟样本当负例。

**验收与回退。** `ImportBehaviorPostgresTest` 扩展为空文件、孤儿、重复、乱序、坏值、批中崩溃和续跑，原库各非目标场景计数及摘要不变。核对训练/验证时间不重叠，至少有预期正负样例。回退取消暂存发布，保留原数据及失败清单。

<a id="item-07"></a>

## 07 点击后新鲜度

**落点。** [RecommendOrchestrator](../../../recsys-rec-engine/src/main/java/com/recsys/recengine/RecommendOrchestrator.java)、`RecCache.java`、`filter/SeenItemsFilter.java` 与 DB/副本两种来源，修改 `RecallWindowProbe`。命中路径在现有已看过滤之前返回。

**流程。** 仅对新请求，在命中后、生成新交付号前对该批 ID 一次求交。DB 按用户和有限 ID 集查询，Redis 用批量成员检查。读取返回 `KNOWN / UNKNOWN`，不再用空集合代表异常。已知无交集直接交付，有交集整批重算并使用同一过滤语义，避免截短后把不足额结果继续缓存。普通已看全覆盖保留既有回退；硬屏蔽永不放行。读源不可用时记录降级，按 Q2 选择可用性或严格模式。历史同号回执不重写。

**验收与回退。** DB 与副本分别在首次可见、TTL 中段、到期前后验证单击、双击、纯曝光、迟写、全部已看和空池。在有替代项的已知反馈样本中，下一次新请求重复数为零，分别测从 API 接受到读源可见、再到结果改变的时长。失败可关闭新鲜度检查或临时旁路缓存，不关闭硬限制。

<a id="item-08"></a>

## 08 冷启与混合负载

**落点。** `ColdCatalogInitialization.java`、`MultiChannelRecallService.java`、`HotReadBudget.java`、`RecallCapacityProbe.java`、[时限矩阵](../../../scripts/test-recall-matrix.sh) 和引擎健康组。

**流程。** 先做无预读首访，再在相同镜像、数据、限额和并发下开启一次性目录预读。预读不签发曝光、不改变已看。就绪判断分为空目录、依赖尚未就绪、成功、超时。只在业务要求必须有目录的配置阻断接流，避免空库重启循环。用请求总时限分配预取、各路和合并时间，采集排队、拒绝、迟到、连接池等待、Redis/PG 回源与宿主资源。单独对比网关冷启、热缓存和失效尖峰。

**验收与回退。** 复跑固定 2 请求/秒、300 秒的 600 个不同用户，既有满额断言在独占和并行构建/离线任务下分别记录，失败不取平均抹平。再按 Q2 峰值阶梯加压并停压验证恢复。明确真实空池返回空、短池不补假数据。预读成本或尾延迟恶化时停增流、撤预读并复查，禁止以放宽时限代替修复。

<a id="item-09"></a>

## 09 CI 验证必需制品

**落点。** [构建流程](../../../.github/workflows/ci.yml)、[发布流程](../../../.github/workflows/release.yml)、[单文件检查](../../../scripts/check_onnx_selfcontained.sh)，复用 02 校验器。源码检查允许无业务模型但要显式显示未验证，制品发布必须有目标清单和检测结果。

**流程。** 普通 CI 使用授权的小型契约夹具，加入缺目录、缺权重、外部权重、错维、错误词表及不可信来源反例。受控发布任务在不推送的镜像和拟挂载目录上运行验证，通过后以已验镜像摘要晋级。每个必需策略有至少一个选定推理测试，读取本轮新生成的 XML，断言实际运行、零跳过、零错误。缺清单不能被空遍历放行。无制品权限的分支只报告覆盖范围。

**验收与回退。** 模拟干净导出无模型、同名替换、仅测试目录有模型、旧报告残留，严格任务全部失败。合规包发布前完成实例探针；保留当前部署和之前合格摘要，失败不更新发布标签。

## 第一批实施记录 · 2026-12-29

**02、09、01 部分完成。** 首批支持 rec-engine 的五维 ONNX 排序。按 [清单示例](CONTRACTS.md#bundle) 准备只读目录，根文件为 `manifest.json`，清单仅一项 required=true 的 onnx，文件恰为 `model/model.onnx` 与 `model/feature_order.json`。清单和顺序文件各不超过 64 KiB，模型不超过 256 MiB。模型输入为动态批次的五维 float 张量 input。特征顺序是训练输出的 JSON 数组，须与 FeatureAssembler 一致。正式摘要从独立批准记录取得。目录引用和清单必须按版本冻结。

在仓库根目录运行。第一条使用 clean verify 产生的本轮测试报告和最终 JAR，只测隔离夹具。第二条校验指定制品，第三条仅校验 Compose 合并结果。

```sh
python3 scripts/verify-serving-bundle.py --ci-fixture --jar recsys-rec-engine/target/recsys-rec-engine-*.jar
python3 scripts/verify-serving-bundle.py --jar recsys-rec-engine/target/recsys-rec-engine-*.jar \
  --directory "$RANK_BUNDLE_DIR" --sha256 "$RANK_BUNDLE_SHA256"
docker compose -f docker/docker-compose.yml -f docker/compose.rank-bundle.yml config --quiet
```

`RANK_BUNDLE_DIR` 指宿主机上可供 UID 1001 读取的绝对路径。覆盖文件仅挂载目录并传入清单摘要，默认 v1 和采集开关不变。配置任一制品属性后，加载失败不再尝试旧 classpath 模型。全局 onnx 依赖现有 readiness，默认 v1 时坏包只导致相应请求回退。回切时停止实验新分配，换回上一对目录和摘要并重启核验。旧配置未提供这两个属性时仍可按既有路径装载。

隔离验证覆盖排序模块 38 项测试、两次干净打包、非特权容器断网只读加载、替换模型后拒绝。探针模型只取输入首列，候选预测值为 0.75 与 0.25。仍缺实际业务包、逐实例验收、实验发布准入、召回和广告宿主适配以及镜像晋级检查。CI 夹具不能证明这些条件已满足。

**06 部分完成。** 新增独立文件预检，未改变旧导入语义。获准的 MovieLens small 输入目录应同时包含 movies.csv 与 ratings.csv。显式给出秒级截点，按两份文件的实际字节和截点计算摘要。只输出汇总。每个文件最多 64 MiB，物品最多 10 万，评分最多 100 万。拒绝空文件、未收录影片、重复用户影片对、超窗和非法半星评分。作业禁止与导入命令混跑。

```sh
java -jar recsys-offline/target/recsys-offline-*.jar --job=dataset-preflight \
  --recsys.offline.movielens-path="$APPROVED_INPUT_DIR" --cutoff-seconds="$CUTOFF_SECONDS"
```

已用断网容器和只读合成文件验证成功与孤儿评分失败。预检不发布数据，不代表真实训练数据已批准。下一步是隔离暂存、批次续跑、核对摘要后发布和 25 的跨实现反馈样例。旧 import-behavior 仍会清理场景，禁止把预检通过当作共享库导入许可。

## 第二批实施记录 · 2026-12-29

**06 已实现隔离评分导入、断点续跑与版本发布。** 新入口 [DatasetImportJob](../../../recsys-offline/src/main/java/com/recsys/offline/DatasetImportJob.java) 仅在单独指定 `dataset-import` 时启动。旧作业和在线库不变。这里的发布仅让指定版本出现在训练视图中，不会修改线上推荐、切换模型或自动选择最新数据。

### 独立训练库准备

- 每个环境使用独立 PostgreSQL 数据库。由迁移账号在空的目标命名空间一次性执行 [V001](../../../recsys-offline/src/main/resources/db/dataset/V001__dataset.sql)，作业不自动建表。隔离数据、正式数据不得共用库。
- 通过受控配置注入 `DATASET_JDBC_URL`、`DATASET_DB_USER`、`DATASET_DB_PASSWORD`。连接格式为 `jdbc:postgresql://主机:端口/训练库`，没有主库默认值。凭据不放进命令行。导入账号和训练读取账号均与迁移账号分离。
- 导入方仅需 training_v1 的 USAGE，dataset_batch、movie、rating 的 SELECT 和 INSERT，以及 dataset_batch 的 committed、state、published_at 三列 UPDATE。禁止对明细 UPDATE、DELETE 和 TRUNCATE。训练方仅需命名空间 USAGE 和 published_movie、published_rating 两个视图的 SELECT。两个视图都必须按同一 dataset_id 过滤。

### 执行与恢复

先运行上节预检，核对来源、范围、影片数、评分数、秒级截点与摘要。将已确认的 64 位小写十六进制摘要作为 DATASET_ID。命令只适用于获准的 MovieLens small 文件。预检和导入均受上节规模限制，导入在内存中保留一次解析的内容，须预留堆空间。

```sh
java -jar recsys-offline/target/recsys-offline-*.jar --job=dataset-import \
  --recsys.offline.movielens-path="$APPROVED_INPUT_DIR" \
  --cutoff-seconds="$CUTOFF_SECONDS" --dataset-id="$DATASET_ID"
```

1. 全量解析并核对摘要后才登记 STAGING。先写影片，再写评分，每批最多 1,000 条。每次锁定该摘要所在版本行，在同一事务内写明细和推进连续行数。两次相同输入可接续同一版本。
2. 中断或提交结果不明时，复用原文件、截点与摘要重跑。文件变化须另做预检。发布前按行号逐页比对每个字段并核对总数，失败仍保持不可见。核对异常应隔离并查证，禁止手调进度或覆盖已发布版本。
3. 发布只提交一次 PUBLISHED 状态与首次时间。训练按已批准的版本读取，保留历史版本。评分视图返回原星数与 Unix 秒，时间分区边界由下游冻结。回退只需停用问题版本，并将读取引用切回已验收版本。

### 本次证据与缺口

合成文件和独立 PostgreSQL 验证了第二批评分检查点失败回滚、同号重跑、并发执行、暂存内容错误、独立新版本、拒绝混跑及旧数据不变。打包后用隔离容器和分权账号从预检跑到发布，读取视图得两条评分、合计 5.5 星，读取方直查底表被拒绝。未导入真实样本，尚未在正式容量下验证。后续按 25 统一反馈定义，再接入 05 的版本化特征构建，另验时间切分和无评分来源的曝光训练分支。

<a id="local-checks"></a>

## 本地文件与版本核验 · 2026-12-29

根目录 .env 的 MOVIELENS_PATH 是相对 offline 模块的路径。项目原目录里有数据、模型和训练导出文件，干净工作树缺少这些忽略文件。脚本的 project 参数指向带文件的原目录，当前代码从脚本所在仓库构建。输入、模型、密钥、测试缓存均不提交。无需载入整份 .env，也不调用外部向量服务。

```sh
PY="$PROJECT/recsys-offline/train/.venv/bin/python"
"$PY" scripts/check_local_recall.py --project "$PROJECT"
"$PY" scripts/check_local_serving.py --project "$PROJECT"
mvn -B -pl recsys-offline -am test -Dtest=DatasetVectorsIT -Dsurefire.failIfNoSpecifiedTests=false
```

- MovieLens small 截至 1537799250 秒，版本 30475b0983e793953d9cc179b3d1898509f5d43bea59a42acb01e19963810bf8。9,742 部影片、100,836 条评分、610 名用户。9,724 部影片有评分，6,298 部进入正反馈热榜。测试使用独立容器，退出即销毁。
- 物品 1～5 的参考分依次为 0.30665475、0.30275393、0.30833380、0.30264062、0.30833380。Python 独立计算五维特征，Java 经已发布视图和 Redis 读取特征，内容类别取自同一文件。RankRouter 实际执行 onnx，核对误差不超过 1e-6。最终引擎 JAR 加载的模型 SHA256 为 ddbce0eefd07c51809b637fb70bc9c16bdcc80653eb6ea9f85a0e434dba33795。临时清单只用于隔离复现，不能替代来源审批。
- 双塔和 TIGER 各覆盖 9,105 部影片，MIND 与 LightGCN 各 5,226 部，图用户 521 名。分母分别为全部影片和全部用户。TIGER 贪心三级命中数为 294、15、7。检查使用本地 CPU 推理和内存向量检索，尚未证明线上召回、增量删除及混合负载表现。

### 构建与核对

沿用独立训练库 DATASET_JDBC_URL、DATASET_DB_USER 和 DATASET_DB_PASSWORD。特征任务另需独立单机 Redis 的 DATASET_REDIS_HOST、DATASET_REDIS_PORT 和可选 DATASET_REDIS_PASSWORD。先发布训练集，再显式选取该版本和不晚于来源的秒级截点。首次 EXPECTED_RELEASE 传 none，之后传预期旧版本的完整 scope:uuid。并发指针变化会让发布失败。

```sh
java -jar recsys-offline/target/recsys-offline-*.jar --job=dataset-features \
  --scope="$SCOPE" --dataset-id="$DATASET_ID" --cutoff-seconds="$CUTOFF_SECONDS" --expected-release="$EXPECTED_RELEASE"
java -jar recsys-offline/target/recsys-offline-*.jar --job=dataset-features \
  --scope="$SCOPE" --dataset-id="$DATASET_ID" --cutoff-seconds="$CUTOFF_SECONDS" --verify-release="$FEATURE_RELEASE"
```

验证命令只读，逐个核对预期物品、用户的所有字段、热榜数量与分数、过期时间及摘要。对结果注入错误后核对失败，不修写。采用单机 Redis 的 Lua 和管线，分区数据保留七天，发布指针和清单提前一小时过期。隔离实例启动时固定 recsys.feature.release 和 recsys.feedback.policy=v2。读取期间不会自动追随新代，须在数据过期前显式更新或回切仍有效的旧代。清单只能证明发布时的校验，若运行期间丢键需重新核对。尚未支持 Redis Cluster。

### 本地向量

独立训练库按序应用 V001__dataset.sql 和 [V002__vectors.sql](../../../recsys-offline/src/main/resources/db/dataset/V002__vectors.sql)，需 pgvector 支持 HNSW、vector_norm 与 l2_normalize。作业只需训练集头和发布视图的读取权限、三个向量表的读和追加权限以及向量头 published_at 列的更新权限。每库一个物理索引和版本，换版使用另一独立库，保留原库回退。默认模型与词表位于 ~/.recsys/models/bge-base-en-v1.5，支持 BGE_MODEL_PATH 与 BGE_VOCAB_PATH。

```sh
java -jar recsys-offline/target/recsys-offline-*.jar --job=dataset-vectors \
  --recsys.embedding.provider=local --scope="$SCOPE" --dataset-id="$DATASET_ID" \
  --cutoff-seconds="$CUTOFF_SECONDS" --item-budget=100
```

版本包含模型与词表字节摘要、预处理、范围、来源和截点。预算用尽可能正常退出，此时检查 published 标志，未发布用原参数续跑。按 4～5 星物品均值归一化生成用户画像。真实 BGE 和隔离 pgvector 在三部合成影片上验证了首轮仅写一条、续跑补齐、旧行未改、同空间最近邻、无历史和跨版本拒绝。还需全量回填、索引计划核验及在线读取切换。

### 复测边界

同机并行启动多组 Testcontainers 时，有一轮 LocalServingIT 进入不可比较分支，原断言未记录具体原因。原生独立数据库复验通过。补充失败原因、特征读取错误计数断言后，使用原 100 ms 读取预算与真实容器独占复跑通过，未发生特征降级。不能据此判定混合负载稳定或证明上次失败的根因。现有本地 ONNX 的 label 输出声明固定为 1，批量运行有形状警告。本次实际消费的 probabilities 形状及五个参考分核对通过，未改写原模型。

<a id="cold-readiness"></a>

## 冷启动目录门槛

`recsys.recall.initialize-catalog=true` 在启动阶段按 COLD 配额直接读目录一次，避开召回中的异常兜底和用户行为路径。单独启用只观察。配置 `recsys.recall.require-catalog=true` 隐含预读，并通过 `coldCatalogReadiness` 阻止未就绪实例接流。两项都默认关闭，关闭后重启恢复旧行为。若配置中心覆盖 readiness 组，必须同时保留 readinessState、modelReadiness 和 coldCatalogReadiness。存活探针不依赖目录。

启动等待上限 5 秒。空结果为 EMPTY，配额不可用或依赖异常为 UNAVAILABLE，超时为 TIMEOUT。强制模式由后续健康检查触发重试，间隔至少 30 秒，旧读取仍在运行时禁止并发重试。首次成功后固定为 READY，只证明启动时可读取。运行期可用性及独占和混合负载下各 600 次满额仍须独立验证。通过 `ColdCatalogInitializationTest` 复验默认关闭、空库策略、故障恢复、并发探测和取消。

JDK 21 下，恢复探针与目录读取分别使用虚拟线程。此前探针在同步方法内等待目录，单载体线程复现时读取超出 5 秒，健康状态在 10 秒后仍未恢复。现在用原子标记限制同一时刻的读取，获得执行权后复核重试间隔和上次线程是否退出。`recoveryWithOneCarrier` 在子进程中限制载体线程为 1，复用首次失败、12 次并发健康探测、最终就绪和总共只读两次的断言。

<a id="capacity-pair"></a>

## 2026-12-29 本地容量对照

使用 `204a8ba2` 同一源码快照中的推荐模块，在独立目录按[长窗命令](../runtime-correctness/RECALL_WINDOWS.md)运行两次 `RecallCapacityProbe#capacity+controls`。JDK 21，2 个可见处理器，768 MiB 堆，每秒 2 个新用户，数据库已看源，默认关闭预读。首访后先复读缓存，再计时 600 个不同用户。真实 PostgreSQL 与 Redis 由独占容器提供。并行组在窗口开始时另起离线模块 DAG 测试、三次编译、广告模拟及热门榜测试。第三次编译发现新增测试的资源关闭方式错误，修正后重编。并行任务只覆盖窗口的一部分，不是持续五分钟的恒定 CPU 压力。

|环境|首访 3 条|窗口毫秒|满额|空结果|P95 毫秒|P99 毫秒|热门 Redis 不可用|热门数据库不可用|COLD 超时|
|---|---|---|---|---|---|---|---|---|---|
|独占|637 ms|300015|600/600|0|77.181|143.002|2|0|0|
|并行|677 ms|300013|600/600|0|174.357|247.887|12|6|2|

分位数仅覆盖自然候选调用。通道计数含首访，不含随后的控制组，可能在同一请求上重叠。两组的短库均返回 2 条、空库返回空，不写完整结果缓存。并行时其他通道补足了结果，尾延迟和单路故障仍需关注。此对照不证明网关耗时、峰值容量、稳定性目标或开启预读后的收益。

在这轮快照之后保留 `redis_unavailable` 总计数，并新增 `recsys.recall.hot.failure`。来源为 redis，原因分为 rejected、wait_timeout、task_timeout 和 execution_error。指标说明本地观察到的失败类别，无法追溯拆分上述旧计数。

<a id="published-indexes"></a>

## 可复现的向量与四路召回 · 2026-12-30

使用项目本地 MovieLens small、BGE、三份 ONNX 及训练目录中的实际导出文件。独占 pgvector 16 库的 V001～V003 各应用一次。范围 `local48`，截点 `1537799250`，数据摘要 `30475b0983e793953d9cc179b3d1898509f5d43bea59a42acb01e19963810bf8`。本次验证的是输入输出一致性，未将全量样本训练结果用于无泄漏的效果评估。

1. 按上文导入并运行 dataset-vectors。第一次预算 100，未发布。中途停止后从已提交的 632 行继续，原始首行时间不变。最终 9,742 部影片、609 名合格用户，唯一没有 4～5 星历史的用户 442 无画像。用户 1 的近邻查询实际命中 `item_vector_v2_cos`，单次取 20 条耗时约 46 ms。只说明该次执行计划。
2. `scripts/check_local_recall.py --project "$PROJECT" --scope local48 --export "$PROBE_RECALL_DIR"` 使用训练虚拟环境在**新目录**生成内容固定的清单。将最后输出的清单摘要从核准配置传入 `PROBE_RECALL_SHA256`，勿在运行时根据待检查文件自动赋值。线上只需要清单、模型、结构和 MIND 词表。
3. 运行下方命令。核对来源和文件、模型真实探针、词表及码本后，导入作业只向本库当前包追加。完整性验证前拒绝读取，重试不改发布时间。每个物理库只接收一版，变更时建新库并保留旧库，失败回到上一组连接、挂载和配置。

```sh
java -jar recsys-offline/target/recsys-offline-*.jar --job=dataset-recall \
  --dataset-id="$PROBE_DATA_ID" --scope=local48 --bundle-dir="$PROBE_RECALL_DIR" \
  --bundle-sha256="$PROBE_RECALL_SHA256"
mvn -pl recsys-rec-engine -am test -Dtest=LocalIndexesIT -Dsurefire.failIfNoSpecifiedTests=false
```

测试读取独占库的 DATASET_JDBC_URL、DATASET_DB_USER、DATASET_DB_PASSWORD，以及导出的 PROBE_DATA_ID、PROBE_RECALL_DIR、PROBE_RECALL_SHA256 和 PROBE_VECTOR_SHA256。此次向量摘要 `d85e8601e92e3d6dbe83922b4f79dde1f89f31bad98488d440cec2e6690218ff`，召回摘要 `369f5459eb0bed9c0ed52dde88bdfe8a3cb2c728fd20f8350f212ebb2b4c3f14`。在服务端显式选择 `recsys.vectors.{enabled,scope,dataset,cutoff-seconds,version}` 与 `recsys.recall-bundle.{enabled,directory,sha256}`。两者均默认关闭，读取使用派生库的只读权限。新输入绕开旧推荐缓存，配置隔离缓存时把两个摘要纳入键。

双塔 9,105 行、MIND 5,226 行、图用户 521 行、图物品 5,226 行、TIGER 码 9,105 行。双塔只有 6,316 种不同向量，近似搜索曾把相似度 0.3190 的重复行排在真实首位 0.7102 之前。MIND 使用数据库默认搜索宽度时曾漏掉一个已知近邻。该规模的 64 维表统一精确排序并用物品编号打破平局，768 维内容向量保留 HNSW。扩展更大索引应重新评估性能及召回率。以固定行为输入校验用户 1 的双塔前两名 2899、3439，图近邻 1197，四兴趣近邻 1718、131724、52328、56286，以及 TIGER 实际返回。双塔挂载损坏仅使双塔不可用。真实用户流量、线上分层收益和生产切换不在本次验证范围内。

<a id="cf-release"></a>

## 协同过滤、Swing 与 IDF 统一发布 · 2026-12-30

`dataset-features` 省略 `--indexes` 保留基础 v2 清单。使用 `--indexes=cf-idf` 生成 v3，发布和 `--verify-release` 逐项重算都传同一参数。读实例使用 `recsys.feedback.policy=v2` 和完整 `recsys.feature.release`，不在请求中追随变动的指针。向量、召回清单和特征同时启用时核对范围与数据版本，向量和特征还要对齐截点。缺少某条索引返回该通道无结果，禁止读取旧键补齐。

- 评分统计覆盖截点内所有记录。只有 4～5 星进入热榜和协同计算，每用户截取最新 500 个不同物品，同秒按原行号倒序。IUF、IIF、Swing 的默认参数与原作业一致，每个索引保留前 50 项。Swing 按完整用户号去重，避免算术合并两个编号时冲突。
- IDF 使用冻结标题和首分类，按 PostgreSQL english 词干在多少篇不同文档出现计算，保留原词别名。键内每条分数和词权均需核对，同时校验数量、TTL 和确定性摘要。单机 Redis 在同一脚本内检查旧指针、建造标记及所有预期键，再写清单和指针。仅用于当前规模的小批次，不在在线 Redis 执行全库扫描。
- 本地 100,836 条评分生成 9,724 组物品特征、610 组用户特征、6,298 个热榜物品、6,191 个 i2i、609 个 u2u、3,629 个 Swing 倒排。9,742 篇文档对应 8,397 组词干、11,766 个兼容词项。只读全量重算一致，内容摘要 `de9c66aed8d38c3111a598ff695930eb2084d3d2f2d0935126c46c3c36c00ec8`。注入截点外评分、稀疏分区、过期发布条件、错误类型、分数篡改和旧键污染，分别验证拒绝、指针不动及读方隔离。

<a id="rank-admission"></a>

<a id="hot-release-guard"></a>

## 固定代热门榜与普通推荐兜底 · 2026-12-31

用本地训练环境执行 `recsys-offline/train/.venv/bin/python -B scripts/check_local_serving.py --admission`。需要 Docker、Java 21、Maven、MovieLens small 和本地 ONNX 文件。命令创建临时 PostgreSQL、Redis 和隔离模型目录，导入评分，生成 local48 固定代，依据 CSV 独立参考分核验两套模型会话。临时数据不写入项目 Redis，导出包不能用于正式审批。原有指定外部 Redis 的双实例测试保持只读，不注入榜单故障。

部署预检和模型心跳读取固定代 `rec:<scope>:<generation>:recall:hot`，成员数应等于清单第 7 个字段，热榜剩余寿命应覆盖仍有效的清单。缺失、数量错误、永久键和提前失效拒绝准入。不会回读旧榜或改写 active。计数和寿命无法识别同数量的内容替换，发布前仍须按冻结评分运行逐键复核。

用同一脚本的 `--gateway --warmup --hot-read` 在隔离网关核验覆盖配置、四路索引和热门候选。普通推荐可在原有应用 Compose 文件之后追加 `-f docker/compose.hot-read.yml`，变更前先做配置预检。此覆盖文件开启并行热门共享读取，目录回源快照最多保留 1 秒，提前 600 毫秒按活跃度限次刷新。只在未固定特征代的目录回源路径使用快照。固定代读取失败时不允许穿透旧目录。无查询的普通 feed 在没有候选且热门和冷启动两路均执行失败时报告服务不可用。两路成功返回空集仍保留空页语义。撤销覆盖文件并重建引擎可恢复原配置。

`python3 -B scripts/check_rank_readiness.py --runtime` 可查看当前进程的召回结果分布、热门读取失败和双路兜底不可用次数。双路故障即使没有产生空页也返回缺口。单路超时可能已被其他路径补齐，不能和空页数相加。比较相同时间窗口时还要检查进程是否重启。

## 多实例准入与镜像核对 · 2026-12-30

依次在独立实验库执行 V001 与 [V002](../../../recsys-rec-engine/src/main/resources/db/experiment-version/V002__rank_admission.sql)。在同一范围配置唯一有效的接流批次、成员名、心跳间隔和只读特征代。从规则基线初始化，确认全部成员升级后才启用实验命令。已有 ONNX 实验须先按原流程退回规则基线，避免没有历史绑定就强行迁入。成员名和实例启动号同时核对，失效旧进程在观察期内会阻止新晋级。

- 使用 [独立参考脚本](../../../scripts/check_local_serving.py) 的 `--project`、`--export`、`--feature-release` 与 `--feature-manifest` 导出新隔离目录。最后一项是从固定代读取的一行特征清单文件。启用向量时另传 `--vector-version`。脚本只生成本地验收材料，运行方另行固定模型清单与参考文件的摘要。Compose 原配置加 [排序挂载](../../../docker/compose.rank-bundle.yml)、[准入](../../../docker/compose.model-admission.yml)。按需加 [向量和召回挂载](../../../docker/compose.published-recall.yml)。覆盖文件不打开命令、采集和生产流量。
- 复用实验心跳，从在线读取器取指定候选和五维特征，每个实例以真实会话重算独立参考分，误差上限 1e-5。模型、向量、目录、数据、范围、清单、探针和特征代冲突均不予准入。缺员、过期、额外进程、同名双启动、部分模型失败时拒绝新 ONNX 臂，保留原号回执。新版本与依据同事务提交。退回 ONNX 版本须匹配原绑定，退回规则无模型依赖。保留旧库、旧目录及上一版应用用于整体恢复。
- 只读 GET `/api/console/readiness` 经网关到引擎，当前支持 host=rec-engine、strategy=onnx、可选 asOf 为 UTC 毫秒。沿用边缘管理员及实时 experiment/current/view 权限，读取记审计，按范围显示当前或历史批次成员、最近成功时间、版本摘要和缺失原因。无期望成员时覆盖率为空。未启用版本与准入开关不注册此接口。
- [双实例验收](../../../recsys-rec-engine/src/test/java/com/recsys/recengine/experiment/LocalRankAdmissionIT.java) 使用本次导出的 PROBE_BUNDLE、PROBE_MANIFEST、PROBE_REFERENCE_SHA256、PROBE_FEATURE_RELEASE 和隔离 Redis，独立实验库由测试创建。两套 Spring 上下文各自加载模型，五个固定分类由夹具提供，权限边界用替身。分别验证只读 403、缺席 409、两实例均一致后成功。该结果不覆盖真实组织、外部目录访问或跨主机网络。

### 镜像与工作流

- 源码 CI 标记构建开始时间，严格核对两个排序套件中的指定推理和失败用例、实际执行及零跳过。镜像构建目标 prebuilt 只复制本次已检 JAR，复用默认镜像的运行层。通过 `scripts/verify-serving-bundle.py --image "$IMAGE_ID" --directory "$RANK_BUNDLE_DIR" --sha256 "$RANK_BUNDLE_SHA256" --build-start "$MARKER"` 验收。镜像 ID 必须来自本地构建，默认用户必须为 appuser 或 1001。关闭网络，根文件系统和挂载只读，JNI 临时目录单独提供。
- GitHub 发布的规则模式只验隔离夹具。指定仓库变量 RECSYS_RELEASE_RANK_MODE=onnx 时还需 RECSYS_RANK_SOURCE_TAG 和 RECSYS_RANK_BUNDLE_SHA256，来源为同仓已批准的独立 Release 中 manifest.json、model.onnx、feature_order.json。缺配置、模式冲突、报告过旧、跳过测试、错误挂载及摘要不符均在推送引擎镜像前失败。扫描与最终标签使用同一构建 ID。发布工作流仅修改和静态核对，未触发远端发布。
- 干净打包通过 32 项网关、排序、实验与实际索引测试。独立 JAR 和本地 arm64 镜像实际加载排序模型 `ddbce0eefd07c51809b637fb70bc9c16bdcc80653eb6ea9f85a0e434dba33795`，另外核对隔离夹具、错误摘要和旧报告拒绝。Compose 覆盖文件通过配置解析。未启用任何共享库迁移或生产切换。

<a id="share-hot"></a>

### 08 按实例合并同一次热门榜读取

仅在并行召回和 `recsys.recall.cache-budget.share-hot=true` 同时启用时生效。仍先取得请求和用户额度。提交其他召回后由协调线程等待固定来源与数量的热门榜。Redis、数据库依旧有独立线程池、熔断、回源上限和快照。首读结束即释放共享项，跟随者只能等到自己的截止时间。用户过滤、曝光、个性化排序及结果缓存各自独立。关闭开关即可恢复原有执行方式。

在隔离目录中打包网关后，按以下方式运行。沿用[原长窗](../runtime-correctness/RECALL_WINDOWS.md)的 JDK 21、容器和 Maven 环境，固定 2 核、768 MiB Java 堆，保持 150 ms 召回时限。网关探针分别传 false 和 true。两个已看源的 300 秒实时时钟检查独立启动，副本用 `-Dprobe.fixed=true`。都使用隔离容器，禁止接入共享库。

```sh
export JAVA_TOOL_OPTIONS="-XX:ActiveProcessorCount=2 -Xmx768m"
mvn -B -DuseFilter=true -pl recsys-gateway -am package -DskipTests
mvn -B -DuseFilter=true -pl recsys-rec-engine -am test -Dsurefire.failIfNoSpecifiedTests=false \
  '-Dtest=RecallGatewayProbe#compare' -Dprobe.initialize=true -Drecsys.behavior.seen-source=db \
  -Dprobe.gateway="$(ls "$PWD"/recsys-gateway/target/recsys-gateway-*.jar)"
mvn -B -DuseFilter=true -pl recsys-rec-engine -am test -Dsurefire.failIfNoSpecifiedTests=false \
  '-Dtest=RecallCapacityProbe#capacity+controls+steps' -Dprobe.initialize=true -Dprobe.requireFull=true \
  -Drecsys.behavior.seen-source=db -Drecsys.recall.cache-budget.share-hot=true \
  -Drecsys.cache.feedback-generations=true -Drecsys.cache.strict-freshness=true \
  -Drecsys.cache.snapshot-namespace=capacity -Drecsys.integration.scope=cap08
mvn -B -DuseFilter=true -pl recsys-rec-engine -am test -Dsurefire.failIfNoSpecifiedTests=false \
  '-Dtest=RecallWindowProbe#window' -Drecsys.cache.rec-ttl-seconds=300 \
  -Drecsys.behavior.seen-source=replica -Dprobe.fixed=true -Drecsys.cache.candidate-checks=true
```

实测两个独立网关进程各发出 12 个不同的曝光编号。未预读时网关启动 6812 ms，首访、命中、异用户、失效后分别为 945、41、44、48 ms。引擎预读用时 75 ms 的一轮网关启动 4865 ms，四次请求为 575、34、30、28 ms。样本很小且背景负载不同，不能据此推断因果。原有召回矩阵独占和并发构建各重复十轮，均达到 200 次正常与 100 次热点拒绝的预期。

未合并时并行构建窗口返回 600/600，P95 与 P99 分别为 110.671 和 242.361 ms。不同用户 8 并发有 3 次空，16 并发有 66 次空。单用户反复失效 16 并发有 145 次因配额未获得结果。启用热门榜合并和[同代计算合并](QUALITY.md#feedback-generation)后复测，逐级 1、4、8、16 并发，各 10 轮，不同用户、缓存命中、同用户每轮先失效三组共 870 次。

初次合并后的并行构建组在五分钟内全额返回，870 次阶梯也全部满额。但独占重放暴露了启动顺序问题。合法空集对照后重新灌入目录，1 秒有效的空快照挡住热门榜，新用户 16 并发时 48 次冷通道拒绝导致空结果。保留原顺序和断言，改为只在批次内共享空集，后续批次仍只允许一次实际回源。非空快照继续复用。短测 870 次全额，停压 2 秒后 20 次恢复正常。

直读与 Kafka 副本各在临期、实际失效后核对点击、重复点击、仅曝光、全部看完四种结果。两轮均通过。前两种不重复，仅曝光不视作已看，全部看完仍按原约定回退。副本确认到偏移 16。单次首条点击从接受到副本可读相差 8358 ms，包含本机消息系统冷启，不推算服务延迟承诺。

保留空集对照的修复后独占实测，预读 55 ms，首访 303 ms，300009 ms 内 600 次全额。P95 为 19.174 ms，P99 为 29.361 ms。首访和后续 600 次的热门、冷启各 601 次有结果，标签均合法空。阶梯 870 次全额。16 并发时新用户、命中、失效的 P99 分别为 27.987、18.179、21.288 ms。不同用户 16 并发的 160 次中热门榜 160 次有结果，冷启和标签分别有 52、60 次拒绝。停压 2 秒后 129 ms 内完成 20 次。以上描述候选与本机观测，不能当作目标环境 SLA 或无降级证明。

同提交 `70538b92` 的代码与同一条长窗命令，再叠加全仓 clean verify 和搜索模型、数据库工作。预读 97 ms，首访 424 ms。300009 ms 内 600 次全额，P95 为 75.311 ms，P99 为 161.357 ms。含首访的热门榜 600 次成功、1 次数据库未按时可用，冷启 601 次成功。阶梯 870 次全额，16 并发新用户、命中、失效的 P99 为 21.185、13.059、51.933 ms，冷启和标签分别有 47、57 次拒绝。停压 2 秒后 155 ms 内 20 次恢复正常。

## 召回与精排同时挂载 · 2026-12-31

本机启动脚本保留原来的 `RECSYS_COMPOSE_OVERRIDE`。只有设置 `RECSYS_RANK_BUNDLE_ENABLED=true` 才追加 `docker/compose.rank-bundle.yml`。在本机配置中指定已核验的 `RANK_BUNDLE_DIR` 和独立确认的 `RANK_BUNDLE_SHA256`。禁止使用临时探针包作正式发布。

1. 用上节镜像命令验证实际推理。运行 `bash scripts/dev-local.sh check preflight`，核对精排清单、文件、只读挂载。两种模型均开启时，范围与数据集必须一致。
2. 确认引擎读取已核验的同版特征后再按环境批准范围更新引擎。挂载本身不改变分桶、特征读取版本或采样策略。部署后运行 `bash scripts/dev-local.sh check live`，复核实际挂载与清单。
3. 独立核对参考分及 `recsys_rank_total` 的 requested、served、reason。出现未就绪、错误回退或特征缺失时不扩大实验。先停新分配，再切回已核验的前版配置和镜像，保留召回挂载。

本次隔离核验使用 9,742 部影片和 100,836 条评分。首次 LocalServingIT 在 Spring 重新绑定后丢失手动选择的特征代，报告 missing_inputs。通过容器属性固定发布代与 v2 口径后，5 条 Java 分数与 Python 参考一致，容差 1e-6。前述本地模型通过打包 JAR 及现有引擎镜像探针。另验收精排与召回共同只读挂载，范围错配被预检拒绝。没有更改运行中的分流或共享数据。

<a id="serving-1231"></a>

## 特征绑定、向量完整性与逐路对照 · 2026-12-31

**01、02、05 的 Docker 接入。** 按[多实例准入](#rank-admission)准备实验库、成员和参考文件。确认当前统一认证范围与模型、特征一致。保留召回挂载和精排包配置，在本地环境配置里设置 `RECSYS_EXPERIMENT_VERSIONS_ENABLED=true`、唯一的 `RECSYS_EXPERIMENT_VERSIONS_INSTANCE`、`RECSYS_EXPERIMENT_VERSIONS_MODEL_ADMISSION=true`、`FEATURE_RELEASE` 和独立核定的 `RANK_PROBE_SHA256`。脚本追加已有的 `compose.model-admission.yml`。保持写命令和采样关闭。

1. `bash scripts/dev-local.sh check preflight` 比对只读目录中的 probe.json、模型、数据集、授权范围、版本和 v2 反馈口径。
2. `bash scripts/dev-local.sh check infra` 通过项目 Redis 的 redis-cli 读取固定代清单和 TTL，核对格式、数据集、完整清单摘要与有效期。即使 active 已变，也只查指定代。发布前仍须用 dataset-features 的 verify-release 完成逐键校验。
3. 部署后用 `bash scripts/dev-local.sh check live` 复核实际环境、只读挂载与探针摘要，再逐成员核对 READY、实际采用数及回退原因。失配时阻止新实验，按前述流程退回规则版本及前版镜像、配置、特征代。

本次只读核验使用 local48 的 v3 清单，覆盖 9,724 个有评分的物品与 610 名用户。隔离 Redis 通过，当前 dev-infra 的 Redis 没有该固定代，检查明确拒绝启动此配置。LocalRankAdmissionIT 的两套独立 Spring 上下文均 READY，20 次隔离请求中 20 次采用 ONNX，0 次回退。沿用上节的固定分类和权限替身，未变更共享库和现有分桶。

**03 的发布完整性。** 发布事务逐项比对来源影片、截至截点给出 4～5 星评分的用户及对应向量，要求单位范数误差不超过 0.001。用缺失影片与多余向量相抵的情况复现旧错误。DatasetVectorsIT 覆盖错误用户、范数异常、回滚和续跑。只读复核现有隔离库的 BGE 版本 `d85e8601e92e3d6dbe83922b4f79dde1f89f31bad98488d440cec2e6690218ff`，9,742 部影片和 609 名合格用户均匹配。

**04、28 的召回对照。** [RecallCohortIT](../../../recsys-rec-engine/src/test/java/com/recsys/recengine/RecallCohortIT.java) 使用同一份冻结历史、独立 Python 参考和前述召回包。对每人执行一次四路融合和四次分别关闭单路的对照，逐项检查候选来源。67 人、335 次融合，共 29,465 对去重的用户与物品。独有数为关闭该路后减少的配对数，共享候选不计入任何一路的独有数。

|通道|有候选人数|原始配对数|独有配对数|
|---|---:|---:|---:|
|双塔|67|13,400|9,769|
|MIND|66|9,862|7,137|
|TIGER|67|1,576|547|
|LightGCN|51|10,200|7,527|

单路限时 3 秒，总限时 5 秒，目的是核对候选集合。仍需在服务实际时限下验收，再跟踪精排、最终曝光和反馈。
