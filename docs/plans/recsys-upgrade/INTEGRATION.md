# 可靠性、真实数据与联调设计 · 10～23

[实施顺序](PLAN.md) · [接口与数据约定](CONTRACTS.md) · [界面](CONSOLE.md) · [验证手册](VERIFICATION.md)

[现有验收基线](../runtime-correctness/FOLLOW_UP_RESULT.md) 与 [企业验证矩阵](../../design/enterprise-reliability/VALIDATION_PLAN.md) 保持有效。以下优先复用已有代码和运行手册。新表另发版本化迁移，真实环境安装、权限下发、切流、采集和付费分别授权。

<a id="item-10"></a>

## 10 S22 转化样本

**落点。** `FrozenAdCvrSamples.java`、`GenAdCvrSamplesJob.java`、`SyncAdEventLogJob.java`、`DataQualityJob.java`、[已有输入契约](../runtime-correctness/CVR_RESULT.md)。保留 S22 已实现的核对逻辑，增加受限快照导出与批准记录校验。

**流程。** 只读检查两片审核列、来源及补洞水位。按单一来源冻结 ad_event 或 ad_event_log，固定偏移区间、输入摘要、点击决策时可用的特征和映射版本。按用户、请求、广告归组，同刻按 ID 裁决，转化只归最近合法先行点击。观察终点同时受切分点与水位限制，未成熟、跨分区泄漏、缺证据分别计数。成熟未转化样本按已有删失约定处理。与线上收费资格的五分钟时限分开定义。

**验收与回退。** 同快照重算的样本、拒绝原因和摘要一致。两源对齐后同窗逐项比较。加入晚提交小 ID、点击前转化、未来特征、时间边界、空正例等反例。目标数据未获 Q1/Q4 批准只保留隔离结果，失败封存问题批次并停下游训练。

<a id="item-11"></a>

## 11 S23 DFM 制品

**落点。** `train_dfm.py`、`DfmCvrService.java`、`AdPipeline.java`、`scripts/check_cvr_rollout.py` 和两个评分宿主配置。沿用 [整包训练与上线检查](../runtime-correctness/CVR_RESULT.md)。

**流程。** 冻结样本、最小分类数量、最高验证 NLL、随机种子与代码版本。无有效最佳轮次或数值异常禁止导出。对 ONNX、schema、词表和 manifest 同目录只读验证，模型输入 dense[N,5]、sparse[N,3]，输出 pcvr[N,1]。按 AD_SERVING_MODE 确定引擎或 ad-serving，先验证关闭态，再在无真实扣费的隔离实例打分，核对候选总数、实际 DFM 采用数和回退原因。试点必须先有批准制品和固定接流集合。

**验收与回退。** Python/Java 批量 1、3 探针绝对误差不大于原约定 1e-5。混版、无候选、错误宿主、计数重置、启用态回退都不能算通过。先关评分，保留旧头或先验路径，再回旧包并复验。

<a id="item-12"></a>

## 12 S24 可信实验

**落点。** `RankRouter.java`、`ExperimentVersionController.java`、`AbEvidenceJob.java`、`AbStats.java`、`ExperimentReportBinding.java`。保留 [S24 的诊断输入](../runtime-correctness/S24_S25_RESULT.md) 和固定 `DIAGNOSTIC_ONLY`。另增 `VerifiedExperimentJob.java` 及 [正式来源契约](CONTRACTS.md#exposure)。

**流程。** 事前登记范围、目标、场景、仅改变 rank 的两个臂、分流单元、最小用户数、MDE、功效、显著性、点击窗、截止水位、污染与回退上限和保护指标。先跑 A/A。单个用户按首次合格曝光确定原始臂，保留实际回退用户在原臂。按曝光号左连接执行证据和经服务端验证的点击，核对可见分母、丢失、跨桶、真实分配比例与延迟。用户聚类计算不确定性，报告原始 CTR、差值、相对提升、区间和检验。CUPED 协变量仅取试验前已成熟数据，与原始值各列分开。预设单次读数或另批序贯方案，不能按结果提前结束。

**验收与回退。** 固定真值、重复、交叉、零基线、延迟、缺版本和样本不足逐一验证。基线为零不显示相对提升，证据不全禁止收益判断，结论允许无显著差异。正式报表按来源与版本重新签发，旧结果不可覆盖。异常时切回已审版本，保留原臂、有效区间和回执。

<a id="item-13"></a>

## 13 S25 联合恢复

**落点。** `scripts/test-recovery-matrix.sh`、`scripts/recovery_evidence.py`、[S25 清单](../runtime-correctness/S24_S25_RESULT.md)、[资金手册](../../design/enterprise-reliability/SANDBOX_BUDGET_RUNBOOK.md)。补充恢复目标、实际切换驱动和无业务明文的逐源摘要。

**流程。** 在独立恢复目标上登记不可变镜像、客户端、配置和密钥引用、备份点、分区下一位点、检查点、撤权及删除高水位。分别运行 in-process 与 gRPC，旧写 → 停止签发 → 单一新写 → 停 → 旧写。新旧客户端同窗读、试点跨上海零点，保留跨日待结资格、未知命令、已记未发和已投影未确认。恢复 PG、配置与事实，校验身份和删除，再恢复投影与消费者；重放只用原 ID。历史缺口无法补齐就保持停写。

**验收与回退。** 每源报告最后连续可恢复点与最终提交点的时间差和条数差，RTO 从故障到业务可用且必要对账完成，积压排空另列。账户按原预算日对齐，可追溯未决、无重复收费和无归属差额。Q5 目标未给时仅报告测量值。恢复失败保留现场、封写并继续回查，禁止回挂过时卷覆盖新写。

<a id="item-14"></a>

## 14 组织身份与资源授权

**落点。** `GatewaySecurityConfig.java`、`EdgeCasdoorProperties.java`、`ConsoleRoutes.java`、`ResourceAccess.java`、前端 `api/auth.ts` 与 `CallbackPage.tsx`，沿用 [接入手册](../../09-权限接入auth-platform.md)。新增资源必须同步外部权限定义和撤权验证。

**流程。** 核实组织、issuer、audience、回调、组到角色映射、内部调用身份与权限服务实际数据源。网关校验登录，服务端强一致检查主体、范围、对象和动作。控制台资源按现行编码，广告主沿用数字 ID，不尝试旧标识二次放行。本人业务另按稳定身份映射，未绑定拒绝。多组织先隔离部署范围。按只读、命令、采集逐项开通。

**验收与回退。** 复用 `scripts/test-catalog-authz.py`，新增真实浏览器登录、过期续期、另一组织、错误对象、无授权直连、撤权后重读、权限服务失联测试。拒绝时数据和写入均为零，审计可查。回退关受影响入口、保留受权回查，不切成演示免登录。

<a id="item-15"></a>

## 15 真实浏览器全链路

**落点。** 保留 `scripts/test-runtime-flow.py --local-demo` 的合成写入用途。新增 `scripts/test-authorized-flow.py` 和 `console/e2e/authorized-flow.spec.ts`，使用批准的隔离身份、真实 OIDC 回调、同源网关和独立引擎、行为服务。不能用页面响应拦截代替联调。

**流程。** 先完成 [30b 交付及回执](QUALITY.md#item-30)，同一批次确认实例、用户映射及开关。浏览器取自然交付、记录可见回执、两次发送同一曝光点击，证据采集器在服务端串接 operationId、exposureId、receiptId、behaviorId、eventId、Kafka 分区和 Seen 投影。原演示、可靠旧行为、受控正式来源分别跑，不能拼接不同批次。验证多标签页重试、身份切换、消费者重启和撤权。

**验收与回退。** 每个有效可见事件只计一次，同一点击一个事实、一个逻辑事件、一个已看效果。另测隐藏标签、未到阈值、重放与前端离线。未授予真实来源时该场景标未验证。按运行号关闭专属资源，只清已登记的测试范围，保留汇总和审计。

<a id="item-16"></a>

## 16 可靠行为与 Seen

**落点。** `BehaviorService.java`、`BehaviorEventConfiguration.java`、`SeenOffsetInitializer.java`、`SeenRecoveryService.java`，逐项按 [行为事件与 Seen 手册](../../design/enterprise-reliability/BEHAVIOR_EVENTS_RUNBOOK.md) 配置。

**流程。** 先迁移 behavior-events V001/V002 和 engine-seen V001，核实唯一来源、事件身份、消费组及下一位点。关闭旧 use-kafka 与 publish-events，再接通 capture、本地事务与 Outbox、LIVE relay，HISTORY 单独审批清单并排空。Seen 的 LEGACY、LIVE、HISTORY 各用独立主题与组，另有自然曝光事件流。先验证消费者恢复再切 replica 读取。重复点击补缺失历史义务，已存在事件不重置。

**验收与回退。** 验证提交前崩溃、提交后未发、发布成功丢确认、投影后未提交位点、毒消息、过期租约。事实与 Outbox 同生同灭，重投无重复效果。异常先切 DB 读，暂停新准入、原 relay 和恢复进程继续处理旧义务，严禁新旧发布器同时接同一事实。

<a id="item-17"></a>

## 17 双分片目录联调

**落点。** `CatalogProperties.java`、`CatalogCommandController.java`、`CatalogSearchController.java`、`CatalogProjectionConfiguration.java`，沿用 [目录手册](../console-renewal/CATALOG.md) 和 [跨片恢复](../../design/enterprise-reliability/CATALOG_EVENTS_RUNBOOK.md)。

**流程。** 两片分别核对 schema、control、拓扑、数据源身份及 writer，关闭旧发布。先影子投影，核对版本、删除墓碑与 Redis。授权列表有上限，超过 5,000 或无法证明完整时拒绝分页。封旧写后全节点严格校验命令头，保持新准入关闭，验证能力与回查，再逐域接流。普通命令绑定广告主，开户遵循既有特殊协议。

**验收与回退。** 分片断开、并发改状态、授权变化、重复、超时、删除后迟到旧事件与滚动部署均验证。跨片不宣称全局事务，分步结果可追溯。关 admission 后保留严格校验、回查、worker、投影与恢复，禁止旧节点绕开。

<a id="item-18"></a>

## 18 正式计费迁移准备

**落点。** `AdPipeline.java`、`FeedOrchestrator.java`、`FeedDeliveryService.java`、`PacingService.java`、`recsys-ad/billing` 与 `recsys-proto` 的 delivery、billing、impression、click、conversion。旧 `/api/feed` 先运行广告管线再频控混排，[广告管线](../../../recsys-ad/src/main/java/com/recsys/ad/AdPipeline.java#L245) 可在最终展示前增加 Redis 消费。隔离它与正式来源。

**流程。** 复用纯候选、精确报价和操作恢复，先频控及最终混排，再按最终广告槽位冻结报价并预占，预占失败重新确定最终布局后才签发，未使用资格幂等释放。服务端绑定来源、主体、资格、位置、版本和时限。先接受有效可见回执，再依资格处理 CPM、CPC 或 CPA，账本和 Outbox 同一 adDb 事务。未知结果按原号查询。GD、oCPM、oCPC、DCO 等未批准组合单独列禁入；新域禁止调用旧扣费，旧来源不能消费新资格。

**验收与回退。** 见 [资金不变量](CONTRACTS.md#money)。被剔除、隐藏、过期、重复和另一主体的资格不收费。并发预算仅剩一笔时最多一次成功。真实期初、存量、渠道与窗口未确认时只做模拟对账。停新签发后仍处理原资格、回查、释放与补发，尚有未决不切回旧计费。

<a id="item-19"></a>

## 19 观测与事件联调

**落点。** `recsys-console/observation` 中 `TraceController.java`、`MetricSeriesController.java`、`IncidentController.java` 与 [观测库手册](../../../recsys-console/src/main/resources/db/observation/README.md)。复用 I1、I2、I4。

**流程。** 安装版本化结构后接入受信的 trace 归属、Tempo、Prometheus、发布与目标记录、值班和脱敏日志。请求固定对象、时窗、许可服务和最大点数，先开读再开事件动作。跨实例分位数从同口径直方图汇总。来源缺失、权限不足、采样不足、无业务量和健康分开显示。按原命令号及 expectedVersion 做认领、移交和恢复。

**验收与回退。** 已知 trace 检查网关、引擎与 gRPC 父子关系，撤权无残留、并发认领一胜、部分数据源失联不报零故障。停动作后保留查询和审计，逐来源撤读取开关。

<a id="item-20"></a>

## 20 冻结实验与回滚

**落点。** `ExperimentVersionController.java`、`ExperimentReportBinding.java`、`ExperimentContextController.java`、`PublishReportsJob.java` 和 [实验版本手册](../console-renewal/EXPERIMENT.md)。现有版本模式要求单范围和同一主库。

**流程。** 备份原层序、盐、权重和覆盖。离线复算固定用户分桶后封旧写、排空在途、摘旧节点并登记成员。新配置按版本条件原子写，按接流成员心跳的共同有效区间绑定报表，缺口留空。老交付使用原版本；报表内容、文件名、运行号和上下文摘要一起冻结。回滚产生新版本，禁止直接覆盖历史。

**验收与回退。** 漏成员、错时钟、心跳中断、跨版本窗口、文件同名异内容、写后丢响应及重发均验证。核对基线分桶与新导入一致，实验生效区间和实际 served 分开。停止新命令时保留原号查询，不恢复 Redis 双写。

<a id="item-21"></a>

## 21 体验采集政策

**落点。** `ExperienceController.java`、`console/src/api/experience.ts`、`api/nav.ts` 和 [体验政策迁移](../../../recsys-console/src/main/resources/db/experience/README.md)。本机已装结构并不等于已有许可。

**流程。** 分离审批者与实际运行连接，检查运行身份无政策修改权。按单组织、构建、模板、时间、采样、额度和保留期批准。先启清理并验证撤销、恢复后复删，再开聚合读，最后开受限发送。现有 EVENTS 只证明事件数。若需按人数抑制或逐人删除，先另行设计，保持停收。敏感页面一律排除，不推送登录、任何凭据、参数、正文或原始错误。

**验收与回退。** 未批准及采样零时零发送，验证限额、多实例并发、撤销即时拒收、清理逾期停收和备份恢复。紧急先 PAUSED，再关网关与接收端及前端构建键；REVOKED 后保留删除任务至完成。

<a id="item-22"></a>

## 22 实时特征投影

**落点。** `ReliableFeatureJob.java`、`FeatureWindows.java`、`FeatureRedisSink.java`、`FeatureReadProperties.java`，按 [C19 手册](../../design/enterprise-reliability/C19_RUNBOOK.md) 指定持久 checkpoint、独占组、命名空间和投影身份。

**流程。** 校验 LIVE 来源与历史保留起点。新投影从足够早的保留位置构建完整窗口，历史补录不进实时窗口。按事件时间、乱序容忍和水位判迟到。校验固定类别与版本，Redis 用租约及窗口摘要替换完整快照，绝对到期。先同窗比较 hot、user、control，再独立切读。旧窗口不得覆盖新窗口。

**验收与回退。** 对迟到、重复、热门过期、Redis 中断、消费后崩溃与重启分别核对参考集合、检查点和位点。写端恢复前可切回离线热度与静态兴趣。命名空间冲突停新作业，不重置既有组。

<a id="item-23"></a>

## 23 Uplift 随机验证

**落点。** `UpliftAssignmentService.java`、`GenAdUpliftSamplesJob.java`、`train_uplift.py`、`UpliftService.java` 与 `BiddingService.java`。核实既有末位机会分配是否满足目标人群和随机单元，不能外推到全部流量。

**正式分配。** [现有末位采集](../../../recsys-ad/src/main/java/com/recsys/ad/UpliftAssignmentService.java#L55) 在冲突、窗口抑制或异常时可能保留展示。正式试点新增 `TrialAssignmentService.java`，在最终机会确定后、预占前按 (scope,experimentVersion,unitId) 唯一冻结原始分组，另按 opportunityId 去重资格。重复请求和丢响应按原键查回；窗口抑制仍遵循该用户已知分组。无法确认资格或分组时关闭该机会并单列证据缺口，禁止按旧策略继续展示，避免把缺口归成对照。对照位不补投同一实验广告，缺口越界停止新增机会。

**流程。** 在事前批准的机会集合中先固定用户分配、入组概率、策略和成熟窗，禁止同一用户跨组或跨训练验证集。对照组该机会不展示、不预占、不扣费。两臂都接独立业务结果，不能只取看到广告后才能产生的归因转化。先核样本比例、缺失、同人污染与 propensity 区间，再报告分段 IPW、AUUC、Qini 和置信范围。采集、影子打分、实际参与竞价分三次开关。

**验收与回退。** 先测同人多次机会、分配写失败、提交后断线与跨日窗口，核对原组不漂移且对照及未知机会曝光、预占、收费均为零。再用已知异质效应合成数据和零效应反例，后用批准成熟数据校验增量与成本。缺独立结果、对照有费用、任一臂无有效正例均停。先退竞价到基线，再停新增采集，已有资格仍按原约定结算。

<a id="local-ad-inference"></a>

## 本地广告制品输入核对 · 2026-12-29

在带训练文件的原项目目录设置 PROJECT 后执行。只读旧版 CSV，使用本机 CPU 验证模型输入顺序、稀疏桶与输出范围。Uplift 还检查用户分区隔离、两组正样本与倾向概率范围。脚本只输出计数、摘要和 LOCAL_INFERENCE_ONLY。

```sh
"$PROJECT/recsys-offline/train/.venv/bin/python" scripts/check_local_ads.py --project "$PROJECT"
```

本地 DFM 的训练与验证行分别为 17,035 和 2,965，单路概率输出可用。Uplift 分别为 4,800 和 1,200，两个潜在结果头均可用。当前 CSV 旁未找到匹配的冻结来源、逐行血缘和审批清单，不能证明转化成熟、真实随机化、无投放对照或真实收益。没有训练新模型、启用线上评分或修改实验。10、11、23 仍按原条件验收。

<a id="local-authorization"></a>

## 从主仓库定位隔离授权验收资料

执行 `python3 scripts/check_local_authz.py`。脚本从 Git 公共目录定位主仓库同级的 `auth-platform`，即使在独立工作树也使用同一份来源。其他布局可传 `--source`。锁定 [S14 原始验收记录](../../design/enterprise-reliability/ER-S14_RESULT.md) 的源码提交和 SpiceDB 镜像 ID。要求已缓存 Maven 依赖及本地 `authzed/spicedb:v1.56.2`。源码归档到临时目录，离线编译权限服务并取同提交的 `recsys.zed`。不改相邻仓库，不使用现有授权关系。

可分别选 `--suite console`、`--suite click-conversion` 或 `--suite reconciliation`。默认串行运行，以免并发重编译共享的 protobuf 生成类。控制台验收额外加载测试资源定义，检查各权限的独立授予、其他主体、其他范围及删除关系后的拒绝。转化和对账复用既有独占宿主。以上均使用隔离身份，不能证明真实组织登录和网关透传。执行 `python3 -B scripts/test_local_authz.py` 可检查镜像不符、缺制品和工作树定位。

<a id="authorized-browser"></a>

## 真实授权码与隔离个人交付 · 2026-12-30

运行 `python3 scripts/test-authorized-flow.py --offline`。准备 JDK 21、Maven 本地依赖、已安装 npm 依赖和 Chromium 的 console、Docker 及本地镜像。Casdoor 引用来自相邻 auth-platform 的部署配置，固定摘要见脚本。数据库、Kafka、Redis 镜像沿用项目容器测试。浏览器配置独立置于 `console/e2e-authorized`，常规浏览器回归不连接登录服务。

脚本建专属网络和身份库，使用新建实例的初始化应用创建一个测试组织、一个共享应用和两名临时用户。只绑定一人的合成用户号与内容，来源锁为 `ISOLATED`。Vite 预览转发至独立 Spring Cloud Gateway 进程，两套 Servlet 端口分别装配实际个人交付、偏好和回执服务，均校验内部签名，行为服务另通过 HTTP 回查交付。推荐的候选和排序端口固定一个 HOT 样例，搜索则在真实 PostgreSQL 安装词典、绑定一个中英片名与合成图片索引，在相同主体及内容许可下经 Redis 配额执行。用户与交付使用本地实现。没有替换网页响应，也没有用此结果证明真实召回质量、线上组织许可或完全独立的服务部署。

核对授权码 S256、用户、签发方、组织、组织派生受众和基础应用。两名用户均经真实回调。第二人无法读取原交付、原回执或代交点击。原用户的第二标签用原命令重试，撤权后新请求和旧交付均拒绝。用浏览器的操作号、交付号、曝光号和回执号核对送达表、可见事实、用户行为与发送记录。浏览器经网关联想、主动上传样图、接受图文搜索并删除原图，核对搜索路径的词法、视觉名次均为 1。返回推荐页重新达到时长后再次提交原曝光的可见命令，四次不同命令只产生三份事实。两项独立曝光对应两条可见消息，点击只产生一个逻辑事件。隔离 Kafka 的分区 0 投递两份点击，已提交位置 2，重启消费者后 Redis 只见一项。未签发 sid，不在该批宣称真实会话信号通过。

诊断仅显示阶段与汇总，记录号只保存于本次临时目录。退出停止子进程，按容器 ID 与本次标签清理临时资源。专用实例不接收存量库地址或共享登录凭据。未连接生产或共享组织。

<a id="cvr-export"></a>
## 受限转化快照与两个评分宿主 · 2026-12-30

**导出入口。** `--job=export-cvr-snapshot` 以独立最小上下文运行，沿用 `DATASET_JDBC_URL`、`DATASET_DB_USER`、`DATASET_DB_PASSWORD` 指向获批的只读来源。另从执行器读取 `RECSYS_CVR_EXPORT_DIR`、`RECSYS_CVR_EXPORT_SHA256`、`RECSYS_CVR_SOURCE_ID`，拒绝命令行另选源或路径。独占绝对目录须为 0700，放置由来源审核方预先冻结的 proof.json，摘要绑定整个文件。按 [S22 输入契约](../runtime-correctness/CVR_RESULT.md) 提供 schemaVersion 1、mode、approvalRef、window、featureOrder。额外字段如下。

|字段|核对方式|
|---|---|
|database、schema、validUntil|在只读可重复读事务中核对实际库和解析后的表归属，只接受持久表。审批到期后不允许提交|
|shardChecks|ds_0、ds_1 两个键分别保存 `scripts/check-cvr-shard.sql` 成功回执的 SHA-256，证明提供方负责两片核对，作业不申请分片写入权限|
|slices|逐分区提供 partition、first、next，针对源端已筛选的专用导出流，前闭后开。不能把未筛选 Kafka 位点或最大业务号当连续区间|
|events|每项提供 id、rowSha256、visibleAt、feature、partition、offset。每个源位点恰好一条，原号唯一。原始字段按 id、kind、requestId、userId、adId、UTC Instant 的顺序编码成紧凑 UTF-8 JSON 数组，再取 SHA-256。时间格式与 `CvrSnapshotExportJob.rowHash` 一致，转换项的 feature 显式为 null|

导出在同一事务中按时间与 ID 逐页重读原库或读仓，空时刻、增删改、位点冲突、来源变化或未清补洞都会拒绝。成功后仅新增 frozen/snapshot.json 和 frozen/receipt.json。保留既有训练入口的独立快照和训练计划审批。导出授权本身不授予训练或上线权限。同目录不覆盖，进程意外中止留下的 .writing 需要保全并用新目录重做。

**隔离复验。** 在安装训练依赖的 Python 下执行 `python -B scripts/check_local_cvr.py --output "$NEW_DIRECTORY" --offline`，保留 JVM 测试日志、样本、整包、两端三段计数器和汇总。先用两片实际建表与审核脚本核对，覆盖低位晚提交、变更、重复位点、过期、无时间、未来特征和双源逐字节一致。合成训练采用每类最少 1 条、2 轮、验证 NLL 上限 10，只验证可执行性。测试代码通过候选校验入口装载合成模型，正式服务仍拒绝同一包。两个宿主分别经 MockMvc 和回环 gRPC 进入实际 AdPipeline，固定候选与特征，核对竞价入参后返回空获胜集，不写曝光、预算或生产存储。指标分别核对关闭、启用、关闭，不能拿此结果替代生产评分准入。

独立 JAR 已按只读事务分页导出 2,500 条隔离输入，逐行核对摘要。两片审核脚本、原库与读仓、成熟窗口、样本生成、计数器检查和 Java 宿主另用小型合成真值。训练为 1 正 2 负、验证为 1 正 1 负，样本 SHA-256 为 `5c7e999109f4b69180a454b9d14df4dd3e10d7d79c4074494a00953db876c4fb`。本机探针为 0.48072153，验证 NLL 0.54384249。两个宿主各三轮，每轮 2 个候选，启用时全部使用 DFM，关闭后恢复旧分数。生产身份验证仍会拒绝该合成制品。

<a id="verified-experiment"></a>
## 12　单次读数和 A/A 先验检查

运行 `--job=verified-experiment --trial-dir="$ABS_DIR" --trial-sha256="$TRIAL_SHA"`。这是独立的只读统计入口。旧 ab-evidence 保留 DIAGNOSTIC_ONLY。复用 [可见事实和点击血缘](QUALITY.md#frozen-feedback)。输入均不允许符号链接。完整字段和样例由 `VerifiedExperimentJob` 的类型与 `VerifiedExperimentJobTest` 共同定义。

|冻结文件|要求|
|---|---|
|design.json|第一期开始前登记的试验与审批号、数据、场景、可见政策、宿主及非排序层摘要、两期版本与窗口、控制比例、历史基线、聚类膨胀系数、单次双侧显著性、功效、绝对最小效应、A/A 等效界、点击窗、CUPED 覆盖和保护阈值|
|aa.json 与 ab.json|各用一份冻结观测。A/A 使用 v1 和 placebo，二者都必须请求 v1、实际执行规则并匹配构建号。A/B 使用 v1 和 onnx，回退保留首组分母。前一期结束和点击观察窗均不得侵入下一期。用户同刻由曝光号裁决|
|trial.json|锁定事前设计、两期输入摘要、运行号、封存时刻、部署摘要、共同有效区间、实例名单和完整请求台账。每个请求绑定用户、时间、版本、非排序层、分组、耗时、成功标志与实际可见曝光号。失败和零曝光请求也入保护指标|

真实来源额外要求 `RECSYS_VERIFIED_DESIGN_SHA256`、`RECSYS_VERIFIED_EXPERIMENT_SHA256`、`RECSYS_VERIFIED_AA_OBSERVATIONS_SHA256` 和 `RECSYS_VERIFIED_OBSERVATIONS_SHA256` 与四份输入一致。部署与指标证据由授权端冻结，摘要不是审批替代品。报告不输出用户、请求或曝光标识。固定读数原子生成 report.json，原文重放结果一致才允许返回，重签用新目录。报告本身不修改分流或发布报表。

分别计算首个分配用户和首个合格可见用户的分组比例检验，原始差异及区间按用户聚类，CUPED 只取先于本期且已成熟的协变量。样本量按登记基线、绝对效应、实际计划配比、双侧检验和设计效应保守取整。A/A 既要通过显著性检查又要求区间完整落入预设等效界。延迟、错误、覆盖、跨桶、名义模型与实际模型不匹配、部署间断或水位不足会阻断。真实可复核读数只允许原始 CTR 差值区间给出方向，区间包含零时保留不显著。基线为零不显示相对提升，隔离数据永远不出收益判断。

**复验。** 在离线模块测试指定 `-Dtest=VerifiedExperimentJobTest -Dexperiment.test.export="$NEW_DIRECTORY" -Dsurefire.failIfNoSpecifiedTests=false` 可导出四个合成输入文件，取 trial.json 的 SHA-256 供 JAR 使用。实测每期 400 位用户，A/A 两组均 25%，A/B 的 25% 与 50% 为构造真值，1 个实际回退保留在实验组，原始差 0.25、约 95% 区间 [0.1581, 0.3419]。实际连续两次执行输出相同，状态 ISOLATED_ONLY，结论 WITHHELD。

<a id="randomized-trial"></a>

## 第 23 项的独立用户分配与评价

在隔离 adDb 安装 `db/ad-trial/V001__assignment.sql`。当前计费所有者同时设置 `recsys.integration.scope`、`recsys.ad.pilot.enabled=true` 与 `recsys.ad.pilot.trials=true` 才装配。仅识别 ISOLATED 政策。指定广告主、机会来源、独立结果来源、目标、批准引用、随机盐、模型摘要、分配概率、验证比例、样本底线、比例容差和时间窗。配置只能停开 admission、observation 或 review，改分配必须换试验版本。停收后原机会仍可查询，原分配不能作为新签发许可。

- `TrialAssignmentService.enter` 以用户首个合格机会固定分组、评分和观察起点。两个不同的散列域分别处理随机分组和训练／验证划分。新机会重用该用户首次分配，原号不同语义冲突，未获数据库确认时返回 UNKNOWN，禁止展示或用旧策略补投。投放事务还须执行 `forReservation`。活动外键包含原机会与投放组标记，对照组无法写预占、可见或收费。
- `observe` 核对独立来源、广告主、目标、业务水位和成熟窗。阳性必须位于左闭右开观察窗，阴性必须显式提交，两组都需要成熟证据。缺失不会自动变成零。来源事件号与用户结果分别唯一。
- `review` 最多纳入 50,000 人。开放招募、概率越界、分组比例异常、观察缺失、未决预占、对照活动或验证集任一组样本不足等均阻止出估计。仅对验证用户按首次评分降序计算逆概率加权的增量、正负分段、累计曲线面积及减去随机排序面积后的 Qini。同分整体插值，固定种子按用户重抽 400 次给出分位区间。费用输出按微元，增量非正时不提供单位增量开销。
- `TrialEvaluationTest` 用 1,600 个已知效应验证用户检查增量 0.125 和 Qini 0.0625。`TrialAssignmentPostgresTest` 覆盖并发、未知回执、写入回滚、跨来源、独立阴性、停止新分配及对照组拦截。合成数据只证明计算和隔离。真实独立标签覆盖、模型效果、影子与增量出价准入需分别验证。

<a id="controlled-ad-delivery"></a>

## 第 18 项的单槽可见资格

在隔离 adDb 安装 [资金](BUSINESS.md#isolated-finance)、[计划](BUSINESS.md#campaign-projection)、[试验](#randomized-trial) 和 `db/ad-pilot/V002__qualification.sql`。额外开启 `recsys.ad.pilot.delivery=true`，并为每个批准客户端、版位和主体分别设置有效资格。所有流量固定 ISOLATED。仅接受已授权的原自然交付上下文，单次 2～50 项、最多一个广告。关闭新签发使用 placement.issuing，停收测量使用 receiving，保留原号回查、清算和超时释放。

- 受信配置决定关键词、底价和收费模式。`AdPipeline.pilotCandidates` 按精确 GSP 报价，过滤 GD、DCO、优化出价和不一致类型。最终频控、去重和混排通过后持久保存自然回退、最终位置、报价及核对摘要。报价先按既有 HALF_UP 规则折算为六位，展示浮点值不得用于收费。准备有效期不超过 30 秒。
- 若指定独立试验，在原准备提交后、任何预占前分配。对照不补投，无法确认或缺模型评分写明 UNKNOWN 并停止向该试验发新机会。锁定原操作、账户后再核实计划、频控和三层限额。拒绝时回自然结果，无半笔资金预占。签发、冻结、试验活动和待发事实同事务完成，收到不明结果按原命令查回。
- 资格不超过原上下文或五分钟。连续可见至少 1 秒、比例至少 50%、非隐藏、服务端经过时间充分才受理。CPM 按单次可见收费，CPC 须先可见再点击，CPA 保留到原转化核准。未使用可显式释放，过期按原日回收。收款凭证、额度、资格终态、试验核对与事件同步落库。事件租约 30 秒，按原字节重发，消费端以 eventId 去重。
- `PilotDeliveryPostgresTest` 覆盖位置去重、资格与主体、撤权、错误证据、不同命令重复点击、停收、过期、发件失败及未知补发。采用可控报价，真实混排和 PostgreSQL 事务。六个并发点击只收费一次，事件落库故障整笔回滚，原号恢复只拍卖一次。控制组同一用户连续三次没有投放、资金变化或试验活动。外部来源、真实可见测量和正式扣款仍未启用。

<a id="pilot-wire"></a>

## 18、23、42、44、45　隔离投放的服务边界与续办

1. 在独立投放库按 [45](BUSINESS.md#isolated-finance)、[42](BUSINESS.md#campaign-projection)、[23](#randomized-trial)、[18](#controlled-ad-delivery)、[44](BUSINESS.md#isolated-conversion) 安装迁移和最小授权。C17 投影需在有效租约内。所有新增开关默认关闭，共用显式的 `recsys.integration.scope`。新计费候选在拍卖前后核对校准表，缺失时仅保留自然内容。
2. 独立投放进程开启 `recsys.ad.pilot` 下的 `enabled、finance、campaigns、delivery、conversions、rpc`，固定 `catalog-source`。独立随机试验另开 `trials`。沿用已启用的内部认证并替换默认密钥。只接受具有 SERVICE 身份、范围匹配、调用方区分的 [16 个 RPC](../../../recsys-proto/src/main/proto/ad_pilot.proto)。引擎与管理服务分别设置 `recsys.security.service-name` 为 `recsys-rec-engine`、`recsys-advertiser`，连接各自隔离的 `grpc.client.ad-serving`。调用上限 4 秒，保留更短的调用时限。超时后先查原号。
3. 由本人网关和引擎开启既有本人鉴权，启用 `recsys.ad.pilot.edge`。引擎在 `recsys.ad.serving.mode=grpc` 时只启用远程所有者。本人仅能 PUT 或 GET `/api/delivery/v1/operations/{uuid}` 与 `/receipts/{uuid}`。签发要求原 FEED、当前可见内容和测量许可，客户端不提供候选或金额。停止测量后拒绝点击、可见确认和重新展示，仍允许原资格释放。两种网关配置都不代理服务器回传。
4. 广告主服务启用 `recsys.ad.pilot.admin` 及对应模块开关。目录发布还需 C17 可靠命令、严格头校验、准入及 `campaign-worker`。读取 `/api/advertiser/{owner}/operation-access` 时由服务端按模块开关、广告主 view/edit 和当前范围的 ad_operations 动作取交集。所有写请求重新查强一致权限。独占验收使用 [权限增量](../../../recsys-advertiser/src/test/resources/console-resources.zed)，未安装到共享权限系统。
5. 合作方仅可直连配置了可信客户证书的 TLS 服务。额外启用 `recsys.ad.pilot.partners.enabled`，在 `clients` 逐项绑定 `source、organization、advertiser-id、certificate-sha` 并匹配投放库 partner 授权。PUT 或 GET `/api/partners/v1/conversions/{uuid}`，PUT `/api/partners/v1/trial-results/{uuid}`。仅接受 4 KiB 内单个严格 JSON，拒绝额外身份头、重复键、金额数字、未知字段和查询串。证书核实来源，归因与结算另行查询。
6. 投放所有者开启 `recsys.ad.pilot.worker` 后分线程续办到期释放、回传、资金和日结。每轮每户只核算最早未结自然日，差异保留 OPEN 并轮转。另开 `relay` 时须指定 `recsys.ad.pilot.kafka.bootstrap-servers`，预建 `pilot-ad-v1-` 加范围 UTF-8 的 SHA-256 小写十六进制主题。关闭发送保留发件义务，先停创建和签发，再核对在途、差异、冻结和未确认事件，最后停执行器。发送确认不等于下游完成去重或对账。

`PilotTradeLoopbackPostgresTest` 在真实环回 gRPC、内部令牌和 PostgreSQL 中使用合成 C17 快照、固定候选和预测分数，验证复核入金、计划发布、CPA 预占、早到转化、可见确认、续办与最终余额。重复回传只有一次扣费。跨角色、跨范围及冒领拒绝。`PartnerMutualTlsTest` 启动临时 Tomcat，用三个短期证书验证接收、未绑定、无证书、伪造头和普通管理路径。此项以受控接收器隔离网络边界，未连真实订单系统。执行 `python3 scripts/check_local_authz.py --suite console` 验证含 8 个新增操作的独占 SpiceDB，包含跨用户、范围、动作和即时撤权。

`BillingEventsKafkaTest#pilotTopicRetainsOriginalBytesOnBrokerAckLoss` 复用隔离 Kafka 与 PostgreSQL。三份 CPC 事实收到持久确认后模拟本地未记成功，经过 30 秒租约，重启生产者续发。主题终点 6，按键归并为 3 份原文，每份两次且字节一致。账本保持一笔入金和一笔扣费，演练余额 100 → 98。

<a id="restore-policy"></a>

### 13、21 恢复时复核撤销与未核准目标

ExperiencePostgresTest 在两套独占 PG16 间以 pg_dump 和 pg_restore 恢复旧聚合。源端在备份后撤销，恢复端按范围、政策版本和构建重新核对授权，确认拒读、拒收、再次清理和清理重放。未连接真实用户数据。

没有 Q5 目标时可用 python3 scripts/recovery_evidence.py --measure-only 快照文件，仅接受未包含 approvedTargets 的隔离快照。仍须提交两种宿主、完整分区与源清单、撤销及删除引用和资金一致性证据。测量成功返回退出码 3、withinTargets=null，禁止当作通过或切换授权。常规模式仍要求已核准目标，0 表示达到目标，1 表示未达到，2 表示证据无效。两种模式均不改变任何环境。

2026-12-30 在独占临时副本执行 bash scripts/test-recovery-matrix.sh，29 套 214 项全部通过，无跳过。另有三个 Python 快照校验测试。初跑发现 Kafka 管理操作超时，复跑遇到删除结果未知、重建后元数据未就绪及联想 503。测试准备阶段改为独立读取分区主节点、同步副本、起始位点和删除结果，联想夹具按真实服务复用数据库连接，保留业务时限和原断言。完整第三轮通过。该脚本未获得联合恢复快照，分项通过不能替代 S25 切换。
