# 身份、交付、目录、观测、实验与流式联调

[总顺序](README.md) · [资源清单与命令约定](LAB.md) · [浏览器和界面](BROWSER.md)

<a id="item-14"></a>
## 14　双组织真实登录与即时撤权

**起点与改动。** [现有实登](../INTEGRATION.md#authorized-browser) 一组织两账号，[授权检查](../../../../scripts/check_local_authz.py) 在另一批运行。保留两个快速入口。新增 `scripts/batch2_identity.py`，从 `scripts/test-authorized-flow.py` 复用独占登录库、临时应用、回环端口及按标签回收。真实权限链复用 `test-catalog-authz.py` 及测试 `console-resources.zed`。核对 `GatewaySecurityConfig`、`EdgeCasdoorProperties`、`PersonalIdentity`、`ResourceAccess`、`AdvertiserAuthz`、[现有接入规则](../../../09-权限接入auth-platform.md)。不改相邻授权库或共享权限模型。

1. `two-org`　按甲、乙分别配置一个 scope、一套单组织网关与服务、专属客户端、独立关系与业务库。允许同一隔离签发方签两个组织，另做错签发方反例。同名用户、相同数字资源号刻意跨组织重复。每组准备已绑定、未绑定普通用户、管理员、广告主经办、复核、只读和无动作权限主体，复用旧角色，职责只靠资源授权区分。
2. 配置 `RECSYS_SECURITY_ENABLED=true`、非默认短期内部密钥、`RECSYS_AUTHZ_MODE=enforce`、专属权限端和 issuer、组织、audience、回调。前后端 client ID 与组织一致。本人域先应用 preferences/V001，按真实声明注册绑定和有效期。`RECSYS_PERSONAL_ENABLED=true`。内部调用验证服务身份、目的和 scope，原访问令牌不下传。
3. 真实授权码与 PKCE S256 回调后验证本人身份、资源读、原号查询和最小写。甲读甲、乙读乙均正常，再用乙访问甲及反向访问，核对同名组、错误对象、未绑定、过期、错误受众、直连缺内部身份。共享应用单受众按项目基础应用派生规则，多受众必须满足 azp。普通本人令牌缺 sid 时保留普通访问，仅会话能力拒绝。
4. `revoke`　先成功读取，删除关系并等权威端确认，再测刚才的页面、原号重读、已打开第二标签、刷新和新命令。另测续期时组织或主体变化、权限服务失联与恢复。旧公开概览不作为授权正例。拒绝时只允许拒绝审计，受限载荷、业务写与跨组织效果为 0。失联不降为演示模式。

**验收与回退。** 输出主体类型 × 组织 × 对象 × 动作的 `access-matrix.json`，标明 issuer 校验、后端判断、数据库前后差与拒绝层，不存令牌。正反向每格实际运行，撤权后先前命中的缓存不能泄漏。停受影响入口，保留受权回查，撤临时关系与客户端。回归 `python3 -B scripts/test_local_authz.py`、`python3 scripts/check_local_authz.py --suite console` 和 `recsys-gateway,recsys-platform,recsys-user / GatewaySecurityConfigTest,PersonalEdgeTest,ResourceAccessTest,PreferencePostgresTest`。权限脚本依赖锁定相邻 Git 提交和本地 SpiceDB 镜像，不满足单列 BLOCKED。

<a id="item-15"></a>
## 15　真实浏览器到常驻 Seen 投影

**起点与改动。** 先跑 `python3 scripts/test-authorized-flow.py --offline`。原 [AuthorizedBrowserFlowIT](../../../../recsys-behavior/src/test/java/com/recsys/behavior/events/AuthorizedBrowserFlowIT.java) 在同一 JVM 内装两个 HTTP 上下文，[AuthorizedEngineFixture](../../../../recsys-behavior/src/test/java/com/recsys/recengine/personal/AuthorizedEngineFixture.java) 固定候选，事后驱动消费。新增 `scripts/batch2_personal.py`，用正式 JAR 启动独立 Gateway、engine、behavior、用户与内容服务，提前启动 relay 与 Seen。新增专属 [浏览器用例](BROWSER.md#flows)。不替换原夹具，不使用 mock 路由、手造回执或业务响应文件。

**准备次序。** 按 [16](../../../design/enterprise-reliability/BEHAVIOR_EVENTS_RUNBOOK.md) 装可靠行为与 engine-seen，再装 [30b](../QUALITY.md#personal-receipts) 的 personal-delivery、personal-receipt V001。先完成 20 的只读版本初始化，登记能验证的版本，禁止用固定版本替身。配置独立身份、真实用户偏好、内容许可、自然交付政策与足量候选。开启引擎 admission、行为 receipts、capture-enabled、personal.relay、行为 events.relay-enabled，配置 engine-url、可信服务名及 Seen LIVE 主题、组、基线。verified 关闭。使用 `PersonalStreams.topic` 产生 `behavior-accepted-v1`、`personal-visible-v1` 加 `.me-ISOLATED-<scope>`。不可复用通用 LIVE 或 HISTORY。先确认各分区 leader、起始/下一位点和唯一所有者，再开始页面操作。

**核实实际读路径。** [引擎默认配置](../../../../recsys-rec-engine/src/main/resources/application.yml)会直读行为库，并在进程内读取用户与内容。15 必须显式设 `SEEN_SOURCE=replica`、`CONTENT_SERVING_MODE=grpc`、`USER_SERVING_MODE=grpc`，启用已看过滤和 TAG 召回，绑定本批两个 gRPC 服务。保留实际生效的 `ReplicaSeenItemsSource`、`GrpcUserProfileReader`、`GrpcContentGateway` 装配证据。以有兴趣类目的正例核对同次 FEED 的 `GetInterests` 和 `BatchGetItems` 两端调用、返回类别、物品号与展示字段摘要、清单中的数据版本和实际下发结果。单独断开两条链路，识别用户降级和内容读取失败。仅有服务存活或页面返回 200 不算联调成功。

1. `visible-click`　新建浏览器上下文，登录，取 FEED 批次，固定一个许可项曝光。按下发阈值观测。基准 natural-text-v1 为连续 1000 ms、可见面积占比至少 50%（5000 bps）、有效期 300000 ms。先隐藏/失焦或不足时长，再合格可见再点击。核浏览器请求、签发与服务端实际接受，逐个曝光计数，其他可见卡片单独登记。
2. `recover-receipt`　同号同参重放、同号异参、双标签异号同曝光、先点后可见、离线后恢复、行为提交后断响应、撤权和另一账号回查。先点等待应返回 202，满足资格后按原号 GET 到终态。异义 409，撤权或错误对象拒绝。禁止遇未知换号补写。另验证旧演示与可靠旧投递各走自己的库和主题，不能形成新本人事实。
3. `restart`　对一次点击制造发送已确认而本地状态未更新，再制造投影已写未提交位点后退出，逐次恢复。比较相同事件字节与实际 Kafka 坐标。重启消费者和引擎，检查位点不跳过，副本里只有一个物品，后续新页确实过滤。单独试毒消息，必须停在原坐标，其他独立组继续推进。

4. `read-path`　另用固定召回、固定排序种子和许可均不变的合成用户，关闭动态增益。先证明目标能入选，再暂停本批 Seen 投影，完成点击并等消息写入。此时行为库已有记录、Redis 还未改变。用新操作号请求同版本 FEED，检查目标仍入选。恢复到该消息后的位点，再以新号请求，确认集合新增目标、目标被过滤，未点击的对照项仍在。不得回放原交付快照。若候选或准入发生漂移、暂停未生效或缺少读取证据，重做对照。

|采样点|按同批原号连接|硬断言|
|---|---|---|
|页面与引擎|operationId → deliveryId → exposureId、receiptRef、位置、策略、实际排序|同号同义同结果，位置、资格与用户相符|
|行为|receipt 命令号 → receiptId → exposureId → behaviorId 与 eventId|目标曝光合格可见 1 次，点击逻辑效果 1 次，事务失败无半笔|
|消息与读取|源 ID、eventId → topic/partition/offset → 投影与 committed next|允许相同字节重投，处理到已冻结末尾，集合增量 1，跨域增量 0|

**验收与回退。** 输出 `flow-joins.json`，实际进程、资源、分区和运行号齐全，不能用两批截图、事后调用测试消费者代替。无 sid 不阻断普通 15，35 单列。停签发、保留有效原资格的核验和排空，撤权立即生效，保留未决队列。回归 `recsys-behavior,recsys-rec-engine / VerifiedReceiptPostgresTest,PersonalChainIntegrationTest,PersonalDeliveryPostgresTest,SeenRecoveryKafkaRedisTest`。

<a id="item-17"></a>
## 17　双分片目录、可靠命令与跨片恢复

**起点与改动。** [目录入口](../../console-renewal/CATALOG.md) 和 [事件恢复](../../../design/enterprise-reliability/CATALOG_EVENTS_RUNBOOK.md) 已覆盖部分分片与原号重放。新增 `scripts/batch2_catalog.py`，扩 `CatalogRecoveryTest`、`CatalogProjectionKafkaTest`。用 `CatalogCommandController`、`CatalogSearchController`、`CatalogRecoveryService` 与 `CatalogProjectionConfiguration` 连接真实广告主管理进程、投影进程和权限端。

1. `topology`　两个 PG 实例分别安装 ad-catalog V001/V002，涉及计划再装 V003。安装消费端 catalog-projection。登记实际物理库、源、topic ID、writer、拓扑，检查两片 control 均 ACTIVE。设置可靠分片资源 sharding-catalog-reliable.yaml、关闭旧 publish/consume、开启 reliable。按手册启影子消费与独占组，核对租约、投影基线和 Redis 后再开放读取。所有可达节点 strict headers 一致、admission 关闭时先验能力与回查，最后仅开放测试写。
2. `owner`　每片至少 2 个广告主，每户 12 个广告，含不同审核状态。校验 `GET /api/advertiser/catalog-capabilities`、`/search` 与 `/{owner}/ad/search`（后两者同前缀）。按 10 条翻页，改授权、筛选、当前页版本与游标，预期冲突回首屏。授权集合 5000 与 5001 分别测，无法证明完整时拒绝。开户只带 X-Catalog-Command-Id，其他写另带 X-Catalog-Advertiser-Id。逐个覆盖现有写操作，普通与开户走各自查回路径。
3. `fanout`　跨两个 owner 发起已有跨片批次。并发同号同意图、同号异意图、最后一次领取后退出、第二片断开、提交丢响应、目录发布成功未确认、旧租约回写和删除后迟到旧事件各一轮。采集父命令、子步骤、轮次、fence、原回执、事件号和投影版本。恢复故障片后按原号查，从未完成步继续，耗尽按原手册受控 RETRY_STEP。仅全部目标完成才允许父完成，部分成功不得回滚另一片已提交事实。

**验收与回退。** `catalog-diff.json` 按 owner 列权威行、事件、Redis、投放副本和删除墓碑。无错片、无版本倒退、无重复业务效果，旧执行者更新行数 0。断片时不返回伪完整页。停网关及服务准入，保留严格头、命令 GET、worker、relay、恢复和投影。执行 `recsys-advertiser,recsys-ad-serving / CatalogApplicationTest,CatalogPhysicalTransactionTest,CatalogWireKafkaTest,CatalogLeaseExitTest,CatalogRecoveryTest,CatalogProjectionKafkaTest,CatalogProjectionPostgresTest,CampaignPostgresTest`。

<a id="item-19"></a>
## 19　追踪、指标和事件处置

**起点与改动。** 原 `ObservationPostgresTest`、`SystemObservationHttpTest` 与 [同期事实面板](../CONSOLE.md#trace-evidence) 保留。新增 `scripts/batch2_observation.py`，使用 [Tempo 配置](../../../../docker/monitoring/tempo.yaml) 和 [Prometheus 配置](../../../../docker/monitoring/prometheus.yml) 的隔离副本，替换为本批目标及随机端口。使用 `recsys-console` 的 `TraceController`、`MetricSeriesController`、`IncidentController` 与 [观测库手册](../../../../recsys-console/src/main/resources/db/observation/README.md)。不启动带固定容器名的共享栈。

1. `collect`　安装 observation/V001，分别给采集、发布与应用角色最小权限。浏览器旧脚本关闭 tracing，另开独占配置。固定采样只用于合成请求，向本机 Tempo 投递，Prometheus 只抓本批实例。先导入一次实际构建发布时间、值班与目标定义，刷新源状态。用至少 15 分钟同一构建的实测窗，覆盖两台实例各 20 个已知请求及一条启用 gRPC 的完整调用。只存模板、授权资源、span 和时间清单，不保存请求原文。无采样的短 ID 不当作 trace。
2. `compare`　由独立采集者在完整 span 到达后生成 obs_trace。按 traceId 验父子、服务、时间、授权资源与窗口，先核完整清单再裁剪。以根时刻 t 对齐 [t−900000,t]，要求有更早发布与业务量。按同口径计数和直方图桶复算 QPS、错误率和尾延迟，禁止平均实例分位。模拟缺段、超时、来源过期、无样本、零请求、撤权。缺证据隐藏受限结果或标未验证，不能补 0。实际采样与静态值班夹具在报告分列。
3. `incident`　按分钟注入受控依赖故障，确认检查键、周期和事件。两名有权当班人并发 CLAIM，同版本仅一人成功。TRANSFER 给另一有效成员，再 RESOLVE，检查 OPEN → ACKNOWLEDGED → RESOLVED、时间线、原号回执和操作者。验证版本落后、过班、移交自己、非法重开、成功丢响应、日志无权限、依赖失联。日志只读脱敏摘要，读追踪另验权限。

**验收与回退。** 输出 `trace-joins.json`、`series-diff.json` 和 `incident-history.json`。受控必采样组期望树逐条闭合，故障组拒绝伪健康，审计逐操作可追。对有界查询验证 4 并发、2 秒、2 MiB 限制，超过 300 段的授权树明确截断。先关 actions、collect，再关新增采样及外部来源读取，保留授权历史。回归 `recsys-console / ObservationPostgresTest,SystemObservationHttpTest`。

<a id="item-20"></a>
## 20　两实例版本、历史绑定与回滚

**起点与改动。** [I6 手册](../../console-renewal/EXPERIMENT.md) 与 [双实例准入](../SERVING.md#rank-admission) 已有上下文级测试。本批新增 `scripts/batch2_versions.py` 和 `recsys-offline` 的 `ExperimentWindowIT.java`。连接 `ExperimentVersionController`、`ExperimentVersionMapper.xml`、`ExperimentReportBinding`、`PublishReportsJob`、`ExperimentContextController`。固定同一组织、scope 和 PG 主库，先装 experiment-version/V001、ab-report-context/V001。若实际库拓扑不满足同库要求，单独建立符合契约的隔离组合，不能跨库拼装一致性。

1. `bootstrap`　固定旧层序、盐、权重、覆盖及 1,000 个合成用户的完整分桶，包含边界桶。关闭旧写并排空旧请求。仅一个未接流实例开启 versions.enabled、唯一 instance 和一次 bootstrap。建立首版后关 bootstrap，再启动第二实例，确认 1,000 个分桶零变化。只读版本可供 15 使用。开启新写前验证旧写拒绝和缺少模型成员拒绝。
2. `overlap`　从本次网关和两个进程的实际命中记录登记 experiment_membership，心跳约 5 秒，隔离批最大间隔可取 15 秒。按每个 (实例,启动号,版本) 的相邻心跳构造左闭右开段，超间隔断开，再裁到成员批次并取全体交集。例如 A 的 v1 为 [0,20)，B 为 [5,15)，共同 v1 只有 [5,15)。A 的 v2 为 [25,50)，B 为 [35,50)，则 [15,35) 不可填。验证错时钟、无心跳、未登记节点、服务重启和成员变更。禁止末点外推。
3. `publish`　打开 commands 与受控 writable。双管理员同时以原版本发不同命令，1 胜、1 冲突，重复原号查同结果。含实际模型的命令先复核每个接流成员的制品和真实打分。改变一项排序配置，冻结请求实际 served 与生效区间。离线按手册开 experiment-context 和同一时区，运行 `--job=ab-report --since=… --until=…` 后 `--job=publish-reports`。核对文件名、运行号、文件摘要、版本片段、缺口及权限。另测同名异文 409、无绑定 404、已知无有效片段空数组、文件丢失与待发续办。一个报告上限 100 段、4 MiB，越界先拆窗。
4. `rollback`　以新 commandId、当前 expectedVersion 和目标历史版本回滚，产生新版本。切换前签发的交付仍按原版本，重开原文件时统计与片段逐字一致。复测权限撤销、指针变化、丢响应原号查询和旧命令重放。配置覆盖不能代替实际排序证据，[12](EXPERIMENTS.md#item-12) 另核完整请求账。

**验收与回退。** 输出 `membership.json`、`effective-diff.json`、`report-bindings.json`。空档错误覆盖 0、历史改写 0、合法请求全可追溯。先关 writable 再关 commands，保留版本读取、历史和命令查询，不能重新启用 Redis 直写。回归 `recsys-rec-engine,recsys-offline,recsys-console / ExperimentVersionPostgresTest,ExperimentVersionCacheTest,ExperimentReportBindingTest,ExperimentReportPostgresTest,ReportPublicationPostgresTest,ExperimentContextPostgresTest`。

<a id="item-22"></a>
## 22　实时窗口、投影与独立切读

**起点与改动。** 扩 `recsys-streaming` 的 `FeatureRecoveryTest`，新增 `scripts/batch2_windows.py` 独立计算逐窗参考并驱动进程退出。复用 `FeatureSettings`、`FeatureWire`、`FeatureWindows`、`FeatureRedisSink` 和实际 HOT、TAG 读取。按 [C19](../../../design/enterprise-reliability/C19_RUNBOOK.md) 运行 `bash recsys-streaming/run-streaming.sh`。设置 RT_RELIABLE、RT_LIVE、RT_SOURCE_ID、RT_PROJECTION_ID、RT_GROUP、RT_NAMESPACE、RT_CHECKPOINT_DIR 和独立 BEHAVIOR_TOPIC。核对集群、topic ID、保留起点、反馈策略、PG 类别基线和当前租约。不能用已提交组位点启动空窗口。

1. `window`　至少 2 分区、100 位合成用户、20 个物品、3 类，另有未知类目。按冻结的反馈策略生成不少于 2,000 条事件，覆盖完整窗口和退出后的空窗。保留每分区顺序、实际到达水位与 heartbeat。默认窗 600 秒、步长 20 秒、乱序 30 秒、新鲜度 120 秒、检查点 10 秒。以另一个小窗夹具测边界，不用短窗替代默认实钟。
2. `oracle`　只接匹配 source 的 BEHAVIOR_POST LIVE。按事件原号和原文字节去重，身份冲突拒绝，事件时刻 ≤ 已生效水位判迟到。按 `[end−window,end)` 和固定正反馈规则累加 item 权重及每人已知类目次数。未知类目不增加类别计数。假设同一用户在同类物品上有两条有效点击，每条权重为 1，重复第一条、另有一次曝光，则 hot 总权重 2，类目计次 2。再送恰在窗尾的正例、同号异文、历史、超容量和未来过远事件，坏输入独立组验证不越位。
3. `switch`　逐窗比 hot、user、users、control.identity/end/digest 及 `end+freshness` 绝对到期。旧窗不得覆盖新窗，过期不能由心跳续命。先在一个引擎设置 `recsys.streaming.namespace`，另一个保留原读，验证已知热门和兴趣能改变实际候选，再换回并核对差异。不能只查 Redis 或看 lag。
4. `restore`　分别删除输出键、断 Redis、写后检查点前退出、保留旧执行者、丢检查点数据文件、重建 topic。停旧写，残余租约等至 60 秒上限，确认唯一恢复者。以 RT_RESTORE 指向完整检查点，检查原身份和位点可用，再重放。身份或保留区间丢失必须阻断，改用新投影从足够早的获准历史重建，不能跳到末尾。

**验收与回退。** 每窗成员与类目计数精确一致，权重同序复算，输出 `window-diff.json`、`offsets.json` 和实际读路径证据。确认同一时刻一个有效 writer，无历史刷新、无丢失、无过期复活。先切回离线热度与静态画像，再停作业并保留检查点和命名空间。回归 `recsys-streaming,recsys-recall / FeatureWireTest,FeatureRedisTest,FeatureRecoveryTest,RealtimeProjectionRedisTest`。
