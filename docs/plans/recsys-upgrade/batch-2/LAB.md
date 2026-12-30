# 隔离环境、运行接口与验收证据

[回到第二批](README.md) · [既有检查与发布规则](../VERIFICATION.md)

<a id="implemented"></a>
## 当前可运行入口

以下命令从干净的任务工作树执行。每次使用新建、无软链接的受限根目录。所有 Java 测试使用本机 Maven 缓存。先准备隔离数据与镜像，保持 Docker 和 Testcontainers 均指向同一个本机 Unix socket。不要让其他构建同时写入当前工作树。

### 基础回归

`component` 只表示既有组件及当前新增用例通过。运行器读取 [固定套件](../../../../scripts/batch2_suites.json)，按编号去重，共 86 个 Java 套件，参数化输入逐个计数。只接受计划内的套件，运行前冻结提交及测试方法。跨进程专项按下文单独执行。仅选 08 的组件回归无需 Docker，包括冷启和两组热门榜受控测试。07 还会显式执行 CandidateMultiInstanceIT。逐方法报告去除环境变量、系统属性和日志后在本地复验，摘要不提供外部签名。运行器中的 74 项场景状态保持 NOT_RUN，未实现的场景参数一律拒绝。汇总文件不授予验收或发布资格。

```bash
umask 077
export NACOS_DISCOVERY=false NACOS_ADDR=127.0.0.1:1
export JAVA_TOOL_OPTIONS="-XX:ActiveProcessorCount=2 -Xmx768m"
BASE=$(mktemp -d)
BASE=$(cd "$BASE" && pwd -P)
ID=$(python3 -c 'import uuid; print(uuid.uuid4())')
ROOT="$BASE/$ID"
PLAN="$BASE/$ID.json"
python3 -B scripts/test_batch2.py
python3 -B scripts/test_isolated_feed_load.py
python3 -B scripts/batch2.py init --plan "$PLAN" --root "$ROOT" --item 14 --item 08
python3 -B scripts/batch2.py check --plan "$PLAN" --root "$ROOT"
python3 -B scripts/batch2.py run --plan "$PLAN" --root "$ROOT"
python3 -B scripts/batch2.py inspect --plan "$PLAN" --root "$ROOT"
python3 -B scripts/batch2.py verify --plan "$PLAN" --root "$ROOT"
python3 -B scripts/batch2.py close --plan "$PLAN" --root "$ROOT"
```

省略 init 的全部 `--item` 才选 21 项。04 要求已核对的 `BATCH2_MIND` 文件。11 需要 `BATCH2_DFM` 指向合成训练目录，`BATCH2_DFM_PIN` 取事先复核的训练清单摘要。不要现场从待验模型生成准入摘要。目录创建后不会复用，失败用 inspect 和受限日志定位，重新执行需另起 UUID。inspect、verify、close 可省略 --plan，使用批次内的计划。verify 从 Git 原始提交重新读取测试方法，旧提交必须在本地可读。close 首次封存时等待 Testcontainers 回收，按日志里记录的完整 ID 核实容器已不存在。失败或中断后用 `python3 -B scripts/batch2.py inspect --root "$ROOT" --live` 查询未回收项。Docker 前后身份必须与批次一致。查询缺项、镜像不符或仍有容器时禁止首次封存。命令不发停止或删除操作。已有封存支持断网复验。未写入日志的资源、网络和卷不能从零条启动记录推断已清理。

### 扩展专项

`PROJECT` 指向有权只读的本地 MovieLens small 和训练制品目录。使用原 [四路召回发布基线](../SERVING.md#published-indexes)，只对比固定输入的实现一致性。本批独立计算 67 名用户的参考结果，用只读账户检查 Java 在线召回，历史来自冻结文件。下列选项仅在显式测试运行时生效。

```bash
PY="$PROJECT/recsys-offline/train/.venv/bin/python"
export BATCH2_DATA="$PROJECT/recsys-offline/data/ml-latest-small"
export PROBE_RECALL_DIR="$BASE/recall"
export BATCH2_COHORT="$BASE/cohort.json"
"$PY" -B scripts/check_local_recall.py --project "$PROJECT" --scope local48 --export "$PROBE_RECALL_DIR"
"$PY" -B scripts/batch2_recall.py --bundle "$PROBE_RECALL_DIR" --data "$BATCH2_DATA" --output "$BATCH2_COHORT"
export BATCH2_MIND="$PROBE_RECALL_DIR/mind_user.onnx"
mvn -o -B -pl recsys-offline,recsys-gateway -am package -DskipTests
export BATCH2_OFFLINE_JAR=$(ls "$PWD"/recsys-offline/target/recsys-offline-*.jar)
mvn -o -B -pl recsys-rec-engine -am test -Dsurefire.failIfNoSpecifiedTests=false \
  -Dtest=RecallCohortIT,CandidateMultiInstanceIT,SharedImageProcessIT,RecCacheRedisTest,SessionInterestScorerTest
"$PY" -B scripts/batch2_cvr.py --output "$BASE/cvr"
mvn -o -B -pl recsys-offline,recsys-ad,recsys-query -am test -Dsurefire.failIfNoSpecifiedTests=false \
  -Dtest=VerifiedExperimentJobTest,TrialEvaluationTest,SearchHoldoutTest,FinanceCommandPostgresTest \
  -Dexperiment.test.export="$BASE/experiment"
python3 -B scripts/batch2_experiment.py "$BASE/experiment"
```

核对每一个点名测试的 XML 及执行数量。07 的两个 JVM 使用固定四候选、真实 Redis 和两份独立编排器。用 `CandidateMultiInstanceIT` 分别在签发前换代和旧键迟到回填两个时点设置屏障。每个进程交替请求 20 次，再各并发请求 8 次，每个场景核对 168 个互不重复的曝光标识。该夹具直接更新反馈状态，未测真实消息消费时延。41 的进程各自装载同一合成索引，通过共享 PG 服务读写，身份采用测试夹具。10 对 15,000 条合成事件按两个来源、两种页大小生成样本。11 使用测试装配的进程内及回环 RPC，真实装配应拒绝合成模型。12 仅支持冻结的 400 人双期 SANDBOX 对照。上述边界不能外推到生产或人工评测。

### 流窗口与网关

单独使用空闲的本机 Docker 环境。22 用两个 Kafka 分区、2,000 条点击和 54 条重复事件校验窗口、绝对过期时间和空窗清理。08 必须先打包网关，独占本机启动的进程，每 500 毫秒计划一个新用户，连续 600 次，最多 16 个在途。用例失败仍要核对已落盘的账，不补发缺位。仅测固定冷用户流量，未覆盖完整混合负载与超载。对照轮另加 `-Drecsys.recall.cache-budget.share-hot=true`，输出改用新文件。保留两轮结果和各自后台负载，禁止据此单独归因。

```bash
mvn -o -B -pl recsys-streaming -am test -Dsurefire.failIfNoSpecifiedTests=false \
  -Dtest=FeatureRecoveryTest#twoPartitionsMatchFrozenWindowAndClearAllUsers
mvn -o -B -pl recsys-rec-engine -am test -Dsurefire.failIfNoSpecifiedTests=false \
  -Dtest=RecallGatewayProbe#compare -Dprobe.initialize=true -Drecsys.behavior.seen-source=db \
  -Dprobe.gateway="$PWD/recsys-gateway/target/recsys-gateway-1.0.0-SNAPSHOT.jar" \
  -Dbatch2.gateway="$BASE/window.json"
python3 -B scripts/check_isolated_feed_load.py "$BASE/window.json"
```

<a id="gateway-measurement"></a>
#### 2026-12-30 网关窗口实测

本地两个 Java 进程、12 个固定物品、规则排序、模拟广告目录，每页 3 项，2 请求/秒，300 秒。按同一客户端单调时钟计算，分位取全部已发请求的最近秩。成功要求主体正确、页内三项唯一、曝光编号不复用。三轮均未满足 600/600。

|轮次|计划 / 发出 / 满额|P50 / P95 / P99 毫秒|非满额观测|
|---|---|---|---|
|其他回归同时运行，默认配置|600 / 600 / 593|68.143 / 412.861 / 1089.355|7 次错误，旧版请求账未记录 HTTP 状态，无法再细分|
|启用 share-hot，本任务暂停其他 Maven 回归|600 / 600 / 599|25.884 / 245.800 / 415.870|全部 HTTP 200。序号 244（从 0 开始）耗时 376.955 毫秒，返回 0 项|
|开启 share-hot 与 600 毫秒临期刷新，增加逐请求采集|600 / 600 / 594|230.994 / 1082.315 / 1782.001|全部 HTTP 200，六次空页均在召回合并时已无候选|

第三轮测试只在合成请求上下文记录通道状态、合并、过滤后和粗排后数量，不改变外部响应，不开 explain。空页序号为 183、204、205、311、331、363。每次均为 HOT.failed、COLD.timeout，TAG 有四次超时、两次按时返回空。全窗 HOT 有 591 次返回候选、9 次失败，COLD 有 523 次返回候选、74 次超时、3 次迟到。此轮启动以来记录到 487 次提前刷新、504 次数据库加载。原始请求账 SHA-256 为 `4d7d55e7ca205641fba54d7d9638e742ece5628cf817b32388a006ab8e475ada`。

复跑第三轮时在网关测试命令添加 `-Drecsys.recall.cache-budget.share-hot=true -Drecsys.recall.cache-budget.refresh-ahead-ms=600`。只在共享读取启用、Redis 未命中且快照尚有效时，允许每个快照在临期阶段向原单线程池提交一次刷新。失败不续期，过期按原时限等待。关闭时恢复 `refresh-ahead-ms=0`。此选项默认关闭，未证明有容量收益。第三轮之后增加了数据库等待超时、任务超时、取消和执行异常的分类；不能将其反推成此次 HOT.failed 的确切原因。

前两轮预读耗时分别为 241.978 和 56.641 毫秒。三轮均有 MIND、TIGER、双塔缺模型提示，未验证高级召回全量链路。配置与后台负载一同变化，无法分离各自的影响。前两轮请求账不能确定空页的内部原因。继续保留原 150 毫秒预算及全分母。前两份匿名 JSON 的 SHA-256 分别为 `8cfac51b846fa2eb5d10ef9c13426afd17cf8da5428a362976f1e8db0a9280b1` 与 `f16fbff70ce582021145ef4f32f18e9cfd417d464c1c87dfc9fb5022de4bdf99`。

### 38、40 离线五臂对比

用 `python3 -B scripts/test_batch2_search.py` 验证计分和拒绝路径。对冻结的合成全标注集运行 `python3 -B scripts/batch2_search.py "$BASE/pool.jsonl" "$BASE/arms.jsonl"`。两个输入分别由独立真值和检索回放产生，每行一个 JSON 对象，字段如下。

- pool 使用字符串 queryId、familyId、snapshot、group，布尔 positive 和 grades（许可物品号字符串到 0～3 的映射）。每个正例必须有至少一个等级 ≥2 的物品。snapshot 需绑定数据、词典、模型和权限版本。
- arms 使用相同 queryId、snapshot、排序后的字符串数组 items、非负整数微秒 us、arm（english、lexical、semantic、fusion、rerank）、status（ok、fallback、timeout、refused、error）。未实际使用目标模型的降级必须标 fallback。每个查询五臂各一行，失败保留空数组。
- 输出全口径和实际成功子集的 NDCG、MRR、Recall（均截断到 10，相关阈值 2），同一词族整组重采样 2,000 次。少于两族不生成区间。失败不计作合法空结果。该工具只做计分，未证明输入来自真实模型或满足盲评要求。

### 身份、目录、计费与实验

以下为显式定向回归，检查每个点名套件的 XML，容器不可用时跳过不计通过。14 使用两套组织配置和同一合成主体，15 重建回执服务，17 由模拟授权引擎提供集合，18 使用隔离 PostgreSQL 和受控时钟，20 从旧覆盖生成首版内容后序列化还原。均未代替多服务端到端演练。

```bash
mvn -o -B -pl recsys-gateway,recsys-behavior,recsys-advertiser,recsys-ad,recsys-rec-engine -am test \
  -Dsurefire.failIfNoSpecifiedTests=false \
  -Dtest=GatewaySecurityConfigTest,PersonalEdgeTest,VerifiedReceiptPostgresTest,AdvertiserAuthzTest,PilotDeliveryPostgresTest,ExperimentVersionCacheTest
```

### 19 同期指标离线核对

`python3 -B scripts/batch2_observation.py "$BASE/metrics.json"` 只复算完整 900 秒、15 秒等间隔的两实例累计计数。输入 instances 为两个不同实例名，release 为固定构建号，fromMs、toMs 为窗口两端，boundsMs 为递增有限正桶上界。samples 为每个实例含首尾共 61 条的数组，行字段为 instance、atMs、release、errors 和 buckets。errors 为累计错误数，buckets 为累计直方图并含末尾正无穷桶。observed 填同窗原始 requests、qps、errorRate、p95、p99，分位用毫秒。缺样、计数重置、重发、构建变化时拒绝出结论。零流量时错误率与分位必须是 null。不要传入不同时间窗的平滑速率或前端舍入值。

### 13 双模式恢复快照复核

`python3 -B scripts/batch2_recovery.py "$BASE/recovery.json"` 在[原快照](RECOVERY.md#item-13)基础上要求以下额外字段。仅用于离线核对，真实来源、目标审批和切换动作需另行验证。无目标时输出 withinTargets=null，工具始终返回 switchAuthorized=false。

- 各模式 runId、账户、资格与事件身份分开。每计费族需有已扣、待扣转已扣、释放三类。ledger 行附事件原始字节的 sha256。每模式 copies 逐份记录 event、stage（outboxPublished、inbox、projection）、copy（物理副本字符串编号）及实际 sha256。
- 每域 expected 与 restored 是独立提取的全量行，字段为 mode、key、fields。fields 为非空对象。按模式、业务键排序，JSON 键排序、UTF-8、紧凑编码、不转义中文，核对两端摘要。
- 每域 journal 需有独立、有序的提交记录。seq 从 1 连续编号，另含 mode、commitId、atMs 和回放前 recoverable 布尔值。首个缺口后停止推进连续水位，首条即缺且无已知恢复点时拒绝。独立复核联合及各模式 RPO，单模式超标不能通过。

```bash
(cd scripts && python3 -B -m unittest test_batch2 test_batch2_resources test_batch2_search test_batch2_observation test_batch2_recovery test_recovery_evidence test_isolated_feed_load test_cvr_rollout test_local_authz)
```

<a id="bootstrap"></a>
## W0 的第一笔提交

新增 `scripts/batch2.py` 和 `scripts/test_batch2.py`，只做本机批次预检、子进程管理和证据校验。先用 Python 标准库、现有脚本和测试类。专项驱动在实施对应编号时再增加，测试容器已经能完成的工作不再写一套。禁止让驱动接受任意 SQL、命令字符串、远程 Docker 地址或外部故障目标。

1. 从干净工作树读 HEAD、工具版本、构建输入和依赖清单。单独登记未纳入 Git 的数据、模型、镜像和相邻授权源码的来源及摘要。没有模型时可跑缺件测试，不能将占位 ONNX 当作实际召回。准备专属临时根，目录 0700、文件 0600，在仓库外，拒绝软链接、目录复用和路径越界。
2. 先写失败用例。模拟错库指纹、未知容器、重复运行号、旧 XML、缺方法、零测试、一个 skipped、非零子进程、重名 suite、无样本、跨作用域回执、连错业务端口、撤销后恢复、半写报告。断言预检失败没有业务调用，采集失败不能写 PASS。再用 `scripts/test_local_authz.py` 和 `ColdCatalogInitializationTest` 跑通正常、丢失证据、重跑三种路径。
3. 资源由本次创建，启动后逐项回读实际身份并原子写清单。全程持有排他锁。按编号、场景和尝试次数建新目录，先写临时文件，再同目录原子发布。外部作用前记录意图和原号，异常退出后仅允许先检查状态。未知操作不换号重发。
4. 驱动监听中断，先停发新请求，再停生产、排空或登记未决、抓取证据，最后按容器 ID、标签、网络及卷的创建记录逆序清理。只停止本次启动且启动时间与命令指纹一致的进程。发现归属不符或资金义务未清时保留现场。禁止按端口杀进程、清整库或清整个 Docker 主机。

### 现有命令

以下在仓库根执行。需要已安装的 JDK 21、Maven、Python、Docker，按需安装 Node 20、Chromium 和训练依赖。先检查镜像和本机缓存。预检本身不启动业务实例。

```bash
git status --short --branch
git rev-parse HEAD
java -version
mvn -version
python3 --version
docker context show
docker version
node --version
python3 -B scripts/test_local_authz.py
mvn -B -pl recsys-rec-engine -am test -Dtest=ColdCatalogInitializationTest -Dsurefire.failIfNoSpecifiedTests=false
```

专项文档中的 `模块 / 类名列表` 按下面的形式执行。模块使用完整 Maven 名称，多个模块逗号分隔。涉及 `IT` 或 `Probe` 必须显式选择并满足对应输入。构建成功后检查模块、本次 XML、类与方法三者。跨模块选择必须逐类有结果，过滤参数只允许依赖模块无匹配。

```bash
mvn -B -pl "$MODULES" -am test -Dsurefire.failIfNoSpecifiedTests=false "-Dtest=$TESTS"
```

各项实测后保留 [后端 CI](../../../../.github/workflows/ci.yml)、[控制台 CI](../../../../.github/workflows/console-ci.yml) 的适用门禁，含 `mvn -B -e clean verify`、制品与错误码、持久化、协议、资金、行为、自然曝光、目录、流式、资源、浏览器和安全检查。先归档本轮报告再 clean。CI 的 job 成功不能替代未纳入 CI 的跨进程场景。

### 拟增命令契约

下方为专项目标接口。当前已有 component 和离线核验命令，见[可运行入口](#implemented)。two-org 等专项选择尚未接通。`ROOT` 指向受限工作目录，`PLAN` 是本轮冻结输入文件。`check` 只检查工具、文件和本地 Docker 上下文，`run` 在通过预检后创建独占资源，`verify` 断网读取证据。`inspect` 只查询归属与未决，`close` 做上述有条件清理。

```bash
python3 -B scripts/batch2.py check --plan "$PLAN" --root "$ROOT"
python3 -B scripts/batch2.py run --plan "$PLAN" --root "$ROOT" --item 14 --case two-org
python3 -B scripts/batch2.py inspect --root "$ROOT"
python3 -B scripts/batch2.py verify --root "$ROOT"
python3 -B scripts/batch2.py close --root "$ROOT"
```

`--item` 是两位原编号。`--case` 必须命中该项固定列表，未指定就逐个执行该项全部适用场景。参数只能缩小已登记的选择。首版只接受 W0 两个自测和已实现的场景，其余返回未实现。单项 verify 与整批 verify 分别核对最初登记的分母，部分执行不得标为整项完成。禁止从待验证输出反推审批摘要。

|文件|字段和检查规则|
|---|---|
|输入 plan.json|`schema=1, runId, revision, items[], scenarios[], seed, scopes[], profiles[], inputs[], limits, targets, exclusions[]`。runId 用新 UUID，revision 为完整提交，scopes 只用 ASCII 字母数字及下划线、连字符，最多 48 位。场景含 item、case、依赖、必跑方法、预期故障及恢复观察项。inputs 为用途、版本、外部固定摘要及许可引用。limits 含每进程资源与每阶段截止。targets 缺省为空|
|resources.json|每项记类型、作用域、归属标签、ID、实际绑定、生成时刻与来源。记录容器镜像 digest、JAR 摘要、PID/启动时间、路由成员、PG 系统标识和库名、Kafka cluster/topic ID 和分区、检查点、Redis 实例/前缀、迁移与挂载清单。凭据只存引用|
|`<item>/<case>/<attempt>/events.jsonl`|每行 `runId, scope, stage, subjectRef, correlationRef, version, source, atMs, observedAtMs, result, evidenceRef`，可选分区/下一位点、逻辑事件号、金额微元、窗口和失败类别。限定类型与大小，去标识后保持同批可关联。长延时用观察者单调时钟，UTC 毫秒仅用于跨进程对齐|
|同目录 result.json|输入摘要、命令模板、前后快照、预期值、实测值、分子分母、错误与跳过、首个失败、停用及恢复、运行状态、原始证据引用与摘要。每次尝试不可覆盖，重测另加修复提交及上次引用|
|summary.json|按 21 项和场景列 expected、executed、passed、failed、blocked、notRun、measured、excluded 与缺口原因，分别列功能、集成、指标、目标环境、授权。摘要生成者重新读证据，缺明细拒绝汇总|

示例片段以一次通过的**合成断言**说明字段语义，无实测含义。意外失败由外层标 FAIL，预期拒绝必须比对错误分类和业务增量后才算通过。

```json
{"item":"07","case":"late-fill","attempt":1,"source":"replica","expected":{"pageSize":3,"repeat":0},"observed":{"pageSize":3,"repeat":0},"denominator":1,"status":"PASS","targetStatus":"NOT_RUN"}
```

<a id="cases"></a>
### 专项场景与驱动对照

下表给出计划实现的 74 种 `--item` 和 `--case` 组合，驱动文件位于 `scripts/`。W0 的两条已有命令仅验证驱动能力，不记作 14 的双组织或 08 的整栈验收。驱动按编号和场景查固定映射，禁止动态拼接脚本路径。每个场景包含对应步骤下的全部分组、反例、恢复与产物。单跑后续场景时，先核验同批次前置产物或在本轮重建需要的状态，未完成前置就返回受阻。

|编号|场景名（按执行次序）|拟接入驱动|
|---|---|---|
|[04](SERVING.md#item-04)|`cohort` `reference` `bad-bundle`|`batch2_recall.py`|
|[07](SERVING.md#item-07)|`fresh-page` `late-fill` `unknown` `delay`|`batch2_feedback.py`|
|[08](SERVING.md#item-08)|`cold` `engine` `gateway` `mixed` `overload`|`check_isolated_feed_load.py`|
|[10](EXPERIMENTS.md#item-10)|`freeze` `lineage` `reject`|`batch2_cvr.py`|
|[11](EXPERIMENTS.md#item-11)|`train` `bundle` `hosts` `reject-online`|`batch2_cvr.py`|
|[12](EXPERIMENTS.md#item-12)|`register` `seal` `independent` `guard`|`batch2_experiment.py`|
|[23](EXPERIMENTS.md#item-23)|`scoring` `assign` `observe` `estimate`|`batch2_uplift.py`|
|[14](INTEGRATION.md#item-14)|`two-org` `revoke`|`batch2_identity.py`|
|[15](INTEGRATION.md#item-15)|`visible-click` `recover-receipt` `restart` `read-path`|`batch2_personal.py`|
|[17](INTEGRATION.md#item-17)|`topology` `owner` `fanout`|`batch2_catalog.py`|
|[19](INTEGRATION.md#item-19)|`collect` `compare` `incident`|`batch2_observation.py`|
|[20](INTEGRATION.md#item-20)|`bootstrap` `overlap` `publish` `rollback`|`batch2_versions.py`|
|[22](INTEGRATION.md#item-22)|`window` `oracle` `switch` `restore`|`batch2_windows.py`|
|[35](SEARCH.md#item-35)|`device` `gain` `close`|`batch2_personal.py`|
|[38](SEARCH.md#item-38)|`dictionary` `holdout`|`batch2_search.py`|
|[39](SEARCH.md#item-39)|`suggest` `ime` `race`|`batch2_search.py`|
|[40](SEARCH.md#item-40)|`ablation` `budget` `compare`|`batch2_search.py`|
|[41](SEARCH.md#item-41)|`cross-node` `delete` `limits`|`batch2_images.py`|
|[18](RECOVERY.md#item-18)|`owner` `final-slot` `settle` `migration`|`batch2_trade.py`|
|[13](RECOVERY.md#item-13)|`inventory` `fence` `restore` `resume` `recheck`|`batch2_recovery.py` 和 `batch2_snapshot.py`|
|[45](RECOVERY.md#item-45)|`approve` `dispatch` `daily` `asymmetric`|`batch2_finance.py`|

## 实例与隔离

```text
Chromium → Vite 同源预览 → Gateway ┬→ rec-engine A/B → user / content 或各自 gRPC
                                  ├→ behavior ↔ 引擎内部核验
                                  ├→ console → 已授权追踪、时序和事件
                                  └→ advertiser → ds_0 / ds_1 → 目录事件
行为事务 → Outbox → Kafka → Seen / Flink 特征 / Flink 会话 → 各自 Redis
引擎 → 本地投放所有者 或 gRPC ad-serving → adDb → 渠道演练、投放事件
服务身份的合成结果源 → 专用双向 TLS 入口 → 投放所有者
只读核验进程 ← 各域授权快照、客户端请求账、分区、时钟与成员清单
```

按最小组合启动。A/B 是同一范围的两个独立引擎进程，组织甲、乙分别拥有自己的范围，不能拿引擎双副本代替双组织。两个容器可证明进程与网络边界，宿主掉电、跨物理机和跨地域分别需要对应设备。没有第二台机器时明确标为同机网络隔离。

|组合|资源与启动顺序|使用项|
|---|---|---|
|数据与计算|PG16，向量库用 pgvector/pg16，Redis 7，离线 JAR 与受限 Python 环境。先输入和版本再导入、再只读加载|04、10～12、38～40|
|登录与个人链|专属 Casdoor 及其库、锁定版本 auth-platform 与 SpiceDB、业务库、Kafka、Redis、服务 → 网关静态路由 → 预览。每个组织独立映射。明确关闭共享 Nacos、外部模型及默认代理|14、15、07、35、39、41|
|实时与观测|按需加独占 Kafka、持久检查点、单写 Flink 作业、受控 Tempo 与 Prometheus、console 和离线发布器。单 broker 仅证明重启和重投，副本容错若列入用例须单开多 broker|08、19、20、22、35|
|广告与账务|双物理目录库、目录投影、adDb、身份隔离的模拟渠道、独占消费者。先投影及权限，再准入。分开构建进程内与远端所有者，禁止二者同时写|11、17、18、23、45|
|恢复|隔离旧站和空白恢复目标。单独的不可变备份和撤权、删除记录。旧新版本皆保留客户端、服务制品和配置引用。恢复目标不连接共享库|13、45|

- **地址**　按 [已有浏览器编排](../../../../scripts/test-authorized-flow.py) 随机回环端口和专用网络运行。由驱动分配配置，仅允许登记的回环端口或本次容器网络。新建子进程使用环境允许列表。拒绝外部连接串、远程集群、共享卷和默认内部密钥。构建依赖准备与演练断网分开。只读探针确认实际服务名、库及 schema、授权范围、写者和 topic ID，漂移立即停新操作。
- **库与迁移**　用各域现有版本脚本、安装器和种子，不修改已发布 SQL。先建立必要基础表，再按专项顺序执行，核对版本摘要与重放行为。不同权威使用分权角色。20 要求同一主库，实验管理与离线发布按表分权。15 的行为与交付应能独立停库。冲突时使用独立组合复演，并标注跨组合不能拼接。验证读取仅限独占合成库快照，不新增线上跨库依赖。
- **容量**　原候选基线固定 2 个可见处理器、768 MiB 堆。其他进程按本机实际可用配额登记 CPU、内存、磁盘、线程、连接池、队列、最大在途数和端到端截止。每库各实例池上限之和加作业和核验连接须低于可用连接数并留恢复连接。磁盘预留源、备份与恢复副本和日志。预算不足拆开组合或阻断，不能私改冻结时限。采样间隔建议 1 秒，记录实际间隔和缺失样本。
- **数据**　默认合成种子 `20261230`。每项记录生成器版本、样本量、分层、时钟、输入摘要与真值来源。模型来源用 [原离线数据流程](../SERVING.md#published-indexes)，已忽略的训练文件不随 Git 工作树出现。仅从有权本地来源只读取用，不自动下载或借用用户运行目录。缺料时组件夹具与实包分栏。
- **时钟与扰动**　耗时用驱动单调时钟。记录服务、数据库及采集器的偏差和采样精度，边界无法分辨时报告区间。跨日使用范围内可控测试时钟或跨真实上海零点，不能修改宿主时间。故障以业务里程碑触发，核实真实效果后才计入，例如待发记录已提交、代理确实断开、分区不可写、旧租约被拒。只在独占资源上暂停、重启或阻断连接。
- **恢复重跑**　对每个写操作保留同一主体、请求指纹和操作号。超时先查回，处理中有限轮询，权限变化立即重验。提交结果不明且无查询能力时记录未决，停止该分支。状态文件无法证明业务提交。回切前关闭新准入，按原权威核对在途及下游，旧写者确实退出后才开单一新写。

## 判定、留证和交接

按最小场景判定。`PASS` 需所有硬断言与有效分母满足。`FAIL` 表示实测违反不变量或已冻结阈值。`BLOCKED` 表示材料、权限、身份、必跑用例或证据缺失。`NOT_RUN` 保留未执行。`MEASURED` 仅有实测，无已批容量或恢复目标。每个维度单独判，功能 PASS 可以与性能 MEASURED 共存。排除项需预先说明，必需场景不能排除后报全通过。

拟增驱动退出码 0 表示已选断言全部通过，1 断言失败，2 受阻或证据不合法，3 只有测量未判目标。混合结果先报失败，再报受阻，再报仅测量，保留全部明细。原始脚本退出语义独立解析，尤其不能将 [13 的退出码 3](RECOVERY.md#item-13) 当成功。缺 XML、跳过、旧结果、无有效样本、错成员、无注入效果和用替身冒充真链均阻断。

工作目录只留受限明细与运行所需材料。原始令牌、登录页面、查询词、图片、个人标识、完整业务载荷不进 Git、CI 日志或公开报告。发布汇总只含脱敏计数、摘要、适用范围及受限引用。清理前核对保留要求、未决事项、旧命令、检查点和删除后的复查结果。保留期限未决不采真实数据。下一次复跑使用新 runId 并显式引用旧证据。
