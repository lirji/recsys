# 双实例观测与 ops2 交接

范围为隔离预演。本文的数值用于复现。正式峰值、延迟、成本、RTO、分源 RPO、值班名单、通知端点、应急与回退负责人、变更窗口、备份位置和保留期均未批准。Q2、Q5 留空，Q6 关闭真实计费、回传、渠道和迁账。禁止向日常栈打流量或导入关系。

## 复现小流量观察

在独占工作树使用 Java 21、独占离线 Maven 缓存、Node、Python 3.11+、PostgreSQL 16 含 pgvector、Redis 7 和 Docker。提前由 s3 给出只读 RELEASE、外部核准的输入摘要 PIN 和配套 BGE 目录。CACHE 是独占缓存，OUT 指向新的绝对路径。各进程使用回环临时端口、本次临时库和测试签名，保留日志，结束后销毁库。对输出目录限制访问，勿提交原始记录。

```bash
set -eu
umask 077
export MAVEN_ARGS="-o -Dmaven.repo.local=${CACHE:?}"
mvn -B -pl recsys-rec-engine,recsys-gateway -am package -DskipTests
python3 -B scripts/ops1_capture.py "$RELEASE" "$PIN" "$BGE" "$OUT"
python3 -B scripts/ops1_window.py "$OUT/events.jsonl" "$OUT/window.json"
python3 -B scripts/batch2_observation.py "$OUT/window.json"
python3 -B scripts/test_ops1_window.py
python3 -B scripts/check_local_authz.py --suite console
mvn -B -pl recsys-console -am test -Dsurefire.failIfNoSpecifiedTests=false \
  -Dtest=ObservationPostgresTest,SystemObservationHttpTest
python3 -B scripts/ops1_incident.py "$RELEASE" "$PIN" "$BGE" "$OUT/incidents" "$CACHE"
```

1. 锁定源码、两个 JAR、配置及开关、数据清单、词表、特征代、召回、模型、探针、授权范围和启动号。以 events.jsonl 的 inputs、revision、process、engine 和 command 为准。网关 X-Pin 仅用于夹具，逐次验证真实成员。预热每台 1 次，随后每 15 秒按 A、B 各 1 次发 3 项推荐，按 recsys_rank_total 进程累计值核每批 ONNX 增量，保留 ServingWindow 五分钟滑窗但不跨淘汰边界作差。检查顺序、交付号和数据库证据，合计窗口 120 请求、360 条交付。
2. 采两端原始 Micrometer Timer，共 61 对点。atMs 为计划刻度，startedMs 和 at 分别为开始毫秒和结束秒。实测延迟超过 3 秒作废。仅接纳单一热用户 ONNX 成功序列，额外结果、换版、分母与末桶不符、重复或漏点都阻断。先合并两机各桶首尾增量，再按桶内线性插值，与逐时隙复算比对。脚本导出的 observed 属于本地计算，没有外部 Prometheus 查询背书。另用 labs/operations 的 active、idle 和 reject 中四个观测样本验证非零错误、无流量及拒绝语义，其余样本用 batch2_recovery.audit。无流量时只有请求数和 QPS 为零。
3. 同窗结束后才依次撤测试权限、撤临时引擎数据库成员表 SELECT、停止 B。按 refused、access-restored、db-denied、db-restored、unknown 和 stopped 对照网关路由、PID、启动号、版本与 db.log。权限不明拒绝操作，依赖故障阻断就绪，断采标未知。停 B 后结束整组，不沿用旧采样恢复接流。
4. 独立分钟演练重新启动同一封存输入的两进程与网关，使用 Ops1IncidentProbe、容器 PostgreSQL、回环 HTTP、诊断与事件服务。仅在隔离引擎库撤去成员表读权限。适配器保留就绪查询 HTTP 状态，以 service:membership 和分钟时隙关联 incidents/events.jsonl 的网关与实际引擎、db.log 的拒绝和 incident-history.json 的处置审计。同槽重采去重，持续异常保留同一事件，两名测试值班员并发抢占、移交后撤权拒绝、源恢复仍需显式关闭，重新异常另开事件。核对两个认领的原号、时间线及审计。值班和权限输入使用测试替身，真实 SpiceDB 授予、跨主体拒绝和撤权另用 console-resources 验证。保留三个套件本轮 XML，任一跳过均不算通过。
5. 交 cases-lab 接手 19。上述数据只覆盖本地 Timer、测试夹具和事件后端。完整 gRPC 追踪树、独立 Tempo/Prometheus、浏览器三页停采时缺口及最近有效时间、外部采集系统的自动关联、真实排班及通知仍需独立取证。静态样本和拆开跑的证据不能拼成联动通过。

## 本轮低流量结果

运行 20270101-022606，源码 `be195021da3e87554f426bce72e3f2bbe2a55e29`，输入清单 SHA-256 `cd5c37cb0d73c783517b47f9ca5d7cf3b8767a7e8b6e3bb39cbc578f7c12bc6a`，预演发布号 `b1dbce35-82be-48ac-b11a-8b3f127e1d7d`。同机不同 JVM，未做整机独占或过载。受限证据在本批 ops1 目录，文件路径相对该目录。

- first 因五分钟 ServingWindow 分钟淘汰中断，短窗从 18 降到 17，进程累计从 19 升到 20。保留失败轮，改用进程累计核对后从头采集。
- second/events.jsonl 的计划时窗为 1798778315103 至 1798779215103 毫秒。成员 a、b 启动号分别为 `8d68240e-b53c-4247-998f-67c302ac44c2` 和 `895b4e48-7fd1-4ea8-ade3-526014f1f93d`。预热 2 次单列，窗口每台 60 次，120/120 ONNX，360 条交付，122 个采样点，最大采集延后约 174 ms。window.json 和 window.log 给出 QPS 0.1333、错误率 0、Timer P95 324.36 ms、P99 411.60 ms。该计时器不含完整网关网络链路。
- **保留性能告警。** 按 15 秒步长复算的 41 个五分钟窗口 P99 在 237.12 至 435.46 ms 之间，连续 600 秒高于仓库 200 ms 告警线。扣除预热后，SEMANTIC 超时 a 为 27/60、b 为 24/60，另有 I2I 和 SWING 各 3 次、TIGER 1 次。第二轮 14 组资源采样没有连接等待，未证明瓶颈原因。ops2 先在独占首档结合线程、分段及查询计划定位，保留原时限和最差轮，不凭满页扩大流量。
- 权限撤回返回 403，撤去 PG 成员表 SELECT 后就绪查询两次返回 500，恢复后两成员均就绪。停止 b 后采集连接拒绝，状态未知。详见 second/db.log、second/events.jsonl。权限平台与观测事件使用不同隔离轮，不能推断真实组织授权或外部通知。
- incidents 独立轮重新装载同版，发布号 `ee4ca216-0410-4974-b92d-c8918b7495bb`。10 次网关探测中 5 次返回 500，对应引擎 PG 日志 5 条拒绝。事件库分钟 29979656 至 29979660 顺序为 FAIL、FAIL、PASS、FAIL、PASS。两名测试值班员同版本认领一成一拒，转交、撤权阻断、恢复、关闭、重新触发及再次关闭后无活动事件。incident-history.json 留存 5 条信号与 9 条审计，其中 2 条是原号回执查询。

## 资源和兼容门槛

- s3 复现组为网关 384 MiB、两引擎各 832 MiB，堆上限合计 2 GiB。各 JVM ActiveProcessorCount=2，非 CPU 隔离配额。另计直接内存、模型会话、线程、本机数据库、采集与驱动。每引擎两池实测 20+10，双机连接上限 60。PG 16 本次上限 100，同一库同时挂两组要 120，必超限。新旧站独立实例，分库不共用同一连接上限。逐库校验所有副本连接池总和、后台、取代期间旧任务、补发、管理与预留连接，超过上限立即停止。
- 当前代码默认慢召回 12 线程排 24、快召回 6 排 12、预取 2 排 4，每台准入 128。两台合计 40 线程、80 队列槽、256 个准入许可。召回共享 150 ms，预取 40 ms。取主库连接 3 秒、SQL 10 秒、Redis 连接及读取各 2 秒、gRPC 单次 800 ms。每次核实实际覆盖配置和重试调用点，旧策略最多两次尝试不能套用到有副作用的请求。超时继续观察底层连接、任务和租约至排空。测试驱动独立记时，不凭服务计数补驱动丢弃。
- 复查网关、双引擎、投放、行为、目录、查询、控制台的制品、路由、实际成员和目的库。此次查到的日常单引擎与预演不同。独立查询进程、Redis 内存上限和淘汰策略、Kafka 各分区保留余量、Flink 完整状态及检查点盘、分片切点均未取得本批目标凭据。禁止把本次单库、无 Kafka 或默认容器无限额当成主备容量。
- 先兼容接收端、读端，再发端，最后才启用获准语义。默认关闭新开关，复跑 GatewayProtocolCompatibilityTest、LegacyDeliveryIntegrationTest、LegacyBehaviorCompatibilityTest、LegacySeenCompatibilityTest、LegacySearchLoopbackTest、AbReportJobTest。两版不可变客户端与服务各自用同一原号查回、读 CAPTURED、旧事件、新义务、报表、权限与删除，再各做一笔独立沙箱命令。源码兼容测试不能代替旧镜像、配置和制品实装，任一缺失禁止回切。
- 离线入口见 PipelineCatalog。只读预检、作业状态与回执优先。冻结输入的样本、向量、索引、评估可在新命名空间重算。DatasetPipeline 的 ranking、recall、quality、full 先核同源、截止与窗口，再依清单登记。ReleaseQuality 过期、缺项或策略不符阻断发布，FeatureRevisions 缺水位或订正断档阻断重建。特征切代、报告发布、目录同步和模型导入按发布处理。CLI 导入覆盖、同步重建、种子、外部向量、账务核对和模拟写均单独受控，禁止定时重放。
- XXL-JOB 入口 recsysDatasetPipeline、recsysReleaseAudit、recsysJobCommands、recsysJobControl、recsysQualityExpiry、recsysAdSimulation 分别处理固定计划、审计、命令、取消、过期及沙箱模拟。管理端 RELEASE_AUDIT 仅按权限 VALIDATE、RUN、RESUME、CANCEL。用 JobRunPostgresTest、ReleaseQualityPostgresTest、OfflineJobHandlerTest、JobConsolePostgresTest 等核租约失效、取代、重复、取消、检查点与原号查询。已提交效果不得因取消或回滚被抹去。

## ops2 串行执行顺序

先取得 ops1 和 s6 两份验收。将 s6 选定提交、依赖、开关、输入、成员、启动号、客户端、模型与发布回执逐项比对预演组。任何改变重新封存并重跑受影响的 s3、19、容量与恢复，禁止拼接不同版本。核验整机时段、各实例及备份的归属。其他工作树、训练、构建、压测退出后开始，不能替别人终止进程。每轮新目录，故障逐项解除、确认排空再进入下一轮。

|组|步骤及分母|停止与复验|
|---|---|---|
|A|冷启动分别关预读、仅初始化、强制目录就绪，每组新进程。覆盖空、2 项、足量、超时、断开|强制模式未就绪禁止接流，预热若产生曝光立即停，恢复后重验|
|B|RecallCapacityProbe 的 capacity、controls、steps。2/s × 300 秒、600 个不同用户，每页 3 项。1、4、8、16 并发各 10 轮各测新用户、命中、失效|充足目录 600/600、870/870，页内唯一，短库 2、空库 0。保留首次失败，不升档|
|C|同输入单引擎再双引擎，关 explain，摘一台再恢复。用 [网关命令](../docs/plans/recsys-upgrade/batch-2/LOAD08.md) 生成本批请求账，另存路由、启动号和逐位交付|缺实例实收证据、缺分母、空交付均停止，不用引擎候选数填充。历史后台 596/600，复查序号 170、175、两次搜索失效及池等待|
|D1|[原组](../docs/plans/recsys-upgrade/VERIFICATION.md#batch-load) 分宿主和 PG/Redis 读源。预热 60 秒，固定并发 1/8/32、开环 10/30/60 每秒，在途上限 64，各级 120 秒 × 3。普通推荐/沙箱混排/冷启或查询 70/20/10，另测普通推荐 80% 单主体|稳定档第 30 秒起 15 秒单独慢 SQL、缩连接池、Redis 失联、gRPC 中断、热点同失效、在途换代。另测后台加热点失效。拒绝旧收费入口，发出、取消与迟写另核|
|D2|每 20 次推荐 12、本人搜索 4、广告试算 2、行为写 2。独占、持续后台、后台加故障轮换三次。每轮预热 30 秒、正式 300 秒、恢复 60 秒。2/s 时分母 360/120/60/60|每 10 秒核后台进度或在途证据。搜索合法空与推荐短页分开，广告试算无账务写，行为按原号核对。MixedGatewayProbe 的直接调用范围见 LOAD08，须另补真实本人入口、行为 HTTP 与下游消费|
|E|开环 2/4/8/16 每秒，各 60 秒，在途上限 16。逐项慢 PG、慢 Redis、外部等待、广告池满、缓存集中到期|超限明确拒绝，广告失败不改变可用自然序列。越权写、未知扣款、无界排队、突破已批保护线立即停止|
|F|停压 2 秒后 20 个正常探针，再观察 60 秒|20/20 满额，最长 I/O 截止后核任务、队列、连接、租约、延迟和未决。未排空不切下一组|

计划数等于未发加已发。已发各有唯一终态，分成功、业务拒绝、系统错误、超时、取消。分业务、宿主、读源、实例、启动号和轮次报成功吞吐、全体与成功子集最近秩 P50/P95/P99、迟到、空短页、满额、单路拒绝及最差轮次。按同一时钟拆网关等待、召回、排序、广告、混排和网络，另计驱动丢弃。没有分段证据留未知。

```bash
# 仅在独占期间分组执行，组间核查上表的停止线
bash scripts/test-recall-matrix.sh
mvn -B -pl recsys-rec-engine -am test -Dsurefire.failIfNoSpecifiedTests=false \
  '-Dtest=RecallCapacityProbe#capacity+controls+steps' -Dprobe.initialize=true \
  -Drecsys.behavior.seen-source=db -Drecsys.recall.cache-budget.share-hot=true \
  -Drecsys.recall.cache-budget.refresh-ahead-ms=600 -Drecsys.recall.cache-budget.timed-refresh=true
# 按 LOAD08 构建并通过同版网关，GATEWAY_LOG 必须来自本轮
python3 -B scripts/check_isolated_feed_load.py "${GATEWAY_LOG:?}"
bash scripts/test-batch2-mixed.sh "$GATEWAY_LOG" smoke alone background fault
# 本地契约与真实恢复分开
bash scripts/test-recovery-matrix.sh
python3 -B scripts/batch2_recovery.py "${ISOLATED_RECOVERY_JSON:?}"
python3 -B scripts/recovery_evidence.py --measure-only "$ISOLATED_RECOVERY_JSON"
```

既有脚本只覆盖矩阵的部分路径。特别是 test-recall-matrix 的并行编译与 test-batch2-mixed 的后台进程，先核验子进程的 Maven 缓存互斥和离线依赖，不能直接让两个 initialize 共写。无 Q5 时快照不得填 approvedTargets，measure-only 退出 3 表示仅测量。

## 告警与恢复

事件以部署 scope 和检查键按自然分钟去重。来源、版本、分母、窗口、阈值依据、最近有效时间及原号在分域证据保存，事件仅存受控分类。下表为首个动作与建议接收职责。除服务探测外，业务告警若无采集接口只作人工停止项。控制台现有检查键只支持 service、latency、data-quality 及具体服务，不得虚报新增联动。

|来源与分母|停止信号、职责和动作|恢复依据|
|---|---|---|
|计费账本、冻结、发件及渠道回执，按原日/账户/币种每笔义务|重复键、账差、渠道未知或积压恶化，财务与投放封受影响账户新增，保留查询、释放和补发|两人分权核对全部原号与期末余额|
|源行、发件、消费、扫描轮次，逐分区及原号|低 ID 漏补、来源改变、死信、撤权复活，数据负责人停发布|源至目标逐列及位点一致，重查撤权|
|成员探针、rank_total、空召回，逐启动号和代次|缺员、混版、双路不可用、主动探针回退，排序负责人停止晋级|退完整稳定组合，双端实际推理和交付复测|
|Redis、Flink 状态、连接池，逐分区及租约|检查点不全、重复写者、代次冲突、失效窗口，实时负责人停读并限制回源|核租约、检查点、窗口年龄与回源占用|
|网关、权限、抓取，按路由和两机 61 对点|撤权后可读、缺片、过期或缺样，平台负责人停增量、保护动作拒绝，观测未知|逐次重验权限与完整新窗口。现有规则抓取失败 1 分钟、5 分钟 P99 超 200 ms 持续 5 分钟，诊断 500 ms 是另一口径，均非 Q5 批准线|

在 /alerts 通过原号认领、转交和解除。停采时 /observability、/diagnosis、/alerts 必须显示缺口和最近有效时间。失去证据关 actions、collect 与外部读取，保留审计。后续恢复后重采，不能自动解除。脚本回退只移除本次新增文件，清理仅限本次进程与临时副本。

两种宿主各自按 [恢复矩阵](../docs/plans/recsys-upgrade/batch-2/RECOVERY.md#item-13) 验 11 个断点。独立备份账务、自然交付、目录、Seen、特征及新增表，留源截点和增量、迁移摘要、授权与删除水位、集群身份与分区下一位点、Flink 全部状态、Redis 重建依据。旧写 → 无写 → 新写 → 无写 → 旧写，每一步实测过期写者影响零行。仅向新空目标恢复，先应用撤权和删除再续办，丢历史、缺分区或检查点不全时阻断。按权威、发件、收件去重、目录、Seen、窗口、报表恢复。核 CPM/CPC/CPA、冻结、过期、未决和 51 户跨页。回切前反向同步已提交增量并复核权限、删除与义务。逐源记录故障前最后提交与回放前连续恢复点的时间差、条数差，回放后差异另报。RTO 截至核账完成，另列可用和积压排空时刻。状态不可解释就保持停写。
