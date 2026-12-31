# 广告、财务和算法平台设计 · 42～48

[实施顺序](PLAN.md) · [接口与数据约定](CONTRACTS.md) · [界面](CONSOLE.md) · [验证手册](VERIFICATION.md)

广告计划、归因、预算、资金和平台操作需要独立权限。既有 [目录契约](../console-renewal/CATALOG.md) 与 [结算契约](../../design/enterprise-reliability/CONTRACTS.md) 继续生效。本章提出的正式交易模型待 Q6 核准，仅允许按批准范围做隔离验证。

<a id="item-42"></a>

## 42 推广计划和广告组

**落点。** `recsys-advertiser` 新增 `CampaignController.java`、`CampaignService.java`、`CampaignMapper.xml` 和 `db/ad-catalog` 的后续版本；扩展 `CatalogWriteRouter.java`、[可靠分片配置](../../../recsys-ad-common/src/main/resources/sharding-catalog-reliable.yaml)、投放侧 `CatalogProjectionMapper.xml`、`AdPipeline.java` 与账户预占服务。

**模型。** 两片按 advertiser_id 与广告同路由，新增 campaign、ad_group、ad_group_binding，主键包含 scope、advertiserId 和资源 ID，外键在同片检查父级归属。关联表记录 adId、groupId、有效版本，活动广告最多一个归属。计划含目标、起止时间、业务时区、日上限和状态，组含人群、出价策略、时段和可选子额度。创意与关键词仍按原 adId 路由，跨片变更通过既有命令步骤处理。为 (advertiser_id,status,id) 与父子游标建索引。

**生效。** DRAFT → ACTIVE ↔ PAUSED → ARCHIVED。草稿也可归档，归档只读。父级暂停遮断投放但不改写每条子状态，重开仍尊重子暂停及审核结果。投放须满足全链有效期交集、状态、审核与人群。预算是各层约束的交集。目录配置通过版本化命令送到账务，adDb 按账户、计划、组固定次序同事务检查并冻结预占，缺版本或摘要不符拒绝新签发。不得依赖两次远程余额读取。旧广告保持原规则，迁移按归属清单试算并显式绑定。

**验收与回退。** 跨广告主挂接、父暂停、错时区、子额度不足、并发最后一份额度、消息乱序和未迁移广告分别验证。新旧候选按白名单差异核对。停新绑定，保留历史版本与在途结算；无法保证父级约束时暂停相关投放。

<a id="item-43"></a>

## 43 投放模拟

**落点。** `BiddingService.java`、`AdMixer.java`、`AdReportJob.java`，新增 `SimulationJob.java`、`SimulationController.java`、`SimulationMapper.xml`。管理端受理请求，离线执行器读取获准的不可变候选/竞争摘要和参数，禁止调用 `AdPipeline.run`。

**流程。** 输入计划版本、时窗、预算、出价、受众快照、目标与随机种子，冻结特征、校准及拍卖版本。按日和人群分层抽样，用纯函数重放资格、模拟预算节奏与频控、竞价、混排、预测点击和转化。覆盖人数按批准的匿名去重单元计算。按抽样权重还原总量，按用户或日期簇重复抽样给出区间，另报历史覆盖、模型回退、未支持条件、估计有效期。缺抽样概率或仅有胜出记录不能给无偏流量估计，显示受限回放。

**验收与回退。** 同输入与种子重跑一致，留出期对比实际覆盖和误差，测试零预算、无竞争、缺模型、极端出价和过期快照。模拟器账号无投放库业务写权，事件、预占、频控和账本零增量。停新任务，保留标记版本的旧结果和可取消运行。

<a id="item-44"></a>

## 44 广告主转化回传

**落点。** 现有 `SearchAdsController.java` 的 `/api/ad/outcome` 接收独立结果，`AdOutcomeService.java` 以 eventId 插入。新增广告主服务器专用 `ConversionInboxController.java`、`ConversionInboxMapper.xml`、`ConversionAttributionService.java`，由 advertiser 验证来源并经内部契约提交到 adDb。保留历史接口及独立结果语义。

**流程。** 将来源凭据映射到固定组织和广告主，绑定事件类型、订单引用、业务主体引用、发生时间和可选交付凭证。先验时间、来源与字段，再在 adDb 以 (scope,source,eventId) 唯一接收，另以 (scope,advertiserId,orderRef,objective,orderLineRef) 去重业务效果。无明细用稳定的订单级标识。相同业务键不同语义进入冲突；改价、取消和退货追加引用原事件的调整，不能覆盖旧事实。原始订单号留在来源方。

**归因。** 区分合法结果、存在触点、通过计费资格和实际入账。按冻结窗口和规则核准触点，保留无触点结果供增量评估。乱序入待关联队列，有界重查，超出资格时限只作分析。只允许经既有结算入口按原资格和事件号核对计费；关联失败不从当前广告反推。浏览器只读受权脱敏状态。

**验收与回退。** 同号重发、异号同单、同单多明细、跨主体、转化先到、晚到、确认丢失和调整事件乱序均验证。每合法业务效果最多一次。停新来源仍能核对已接收事件和原资格。

<a id="item-45"></a>

## 45 广告财务中心

**落点。** `BudgetAccountService.java`、`BillingRecoveryService.java`、`BillingReconciliationJob.java`、`SandboxReconciliationController.java` 作为核对基础。正式域在 adDb 另建 `db/finance/V001__journal.sql`、`FinanceCommandService.java`、`FinanceMapper.xml` 与受限内部接口；广告主管理服务提供授权视图，控制台不得直连资金库。

**分期。** 第一步以隔离资金事件生成只读账单与差异。第二步用渠道替身验证充值、退款、并发及冲正。第三步仅在 Q6 批准且重跑 13 后接实际渠道。现有预算上限不是可提现余额。账务按 [资金规则](CONTRACTS.md#money) 维护不可变凭证，渠道结果与内部入账分别核对。

**流程。** 经办发起、另一有权主体复核同一条件摘要。审批改变、金额或账户变化都须重新确认。提交与 Outbox 同事务，渠道侧按原业务号受理与查询。入账时锁定账户和原交易，写唯一凭证、平衡分录、余额版本与事件。退款申请先预留可退额，失败释放，未知保留，已退款与待退合计不得超过原可退金额；不能挤占在途的广告冻结资金。账期关闭后差错另期冲正并关联原期，日结从上期结余和逐笔明细复算。差异保持开放直至有凭证证明解决。

**验收与回退。** 模拟充值超时但成功、同一渠道回执重放、两笔并发全额退款、本人复核、日切、对账文件缺行与恢复后重发。账实、借贷、余额差异为零或列明未决并阻断结账。紧急关创建和下发，保留渠道回调验真、查询、清算和人工核对；禁止盲退和删账。

<a id="item-46"></a>

## 46 模型管理

**落点。** 复用 02 清单、01 探针、20 冻结版本和 `ShadowRankRunner.java`。管理侧新增 `ModelRegistryController.java`、`ModelReleaseService.java`、`ModelRegistryMapper.xml`。部署执行器与控制台分权，实例只读获准包，不能由浏览器上传可执行物或传任意路径。

**流程。** 不可变版本关联样本、特征顺序及版本、代码、训练参数、模型/词表摘要、离线评测、批准范围和宿主。发布命令经历 REGISTERED → VALIDATED → APPROVED → SHADOW → CANARY → ACTIVE → RETIRED，任一检查未通过进入 BLOCKED。单范围、策略、部署目标只允许一次在途切换。按成员清单核对每个实例的实际加载、推理、尾延迟及资源。影子只报告差异和开销，灰度沿用分桶与保护指标。新旧包预留足够容量后再扩。

**验收与回退。** 错特征顺序、清单被替换、部分实例不可用、审批撤回和并发晋级均阻断。回滚命令指向上一完整兼容组合，重新生成发布记录，核实实际摘要和新请求命中；引用未解除的旧制品不可回收。

<a id="item-47"></a>

## 47 特征管理

**落点。** `FeatureAssembler.java`、`AsOfFeatureBuilder.java`、`RedisFeatureService.java`、`FeatureStatsMapper.xml`、`FeatureWindows.java` 和 `DataQualityJob.java`。新增 `FeatureCatalogController.java`、`FeatureDefinitionMapper.xml` 与离线 `FeatureParityJob.java`。

**流程。** 定义含实体键、稳定 code、类型与维度、缺省值、事件时间、可用时间、窗口、来源、计算版本、刷新、有效期、敏感级别、负责人和消费者。主键为范围、特征、版本，依赖图拒绝环。特征集合显式排列，缺失掩码与合法零值分开。声明 → 回填新代 → 离在线同时间点对照 → 消费者兼容确认 → 切读 → 旧版退役。既有五维与扩展八维模型分别绑定，不就地改列。离线读取同时满足事件时间和可用时间不晚于决策时刻。

**验收与回退。** 固定黄金样本逐字段比对，整数一致、浮点容差随定义登记。验证迟到修订、类型变化、过期、未授权预览、删除传播和回滚后墓碑不复活。缺关键特征禁止模型晋级。回切旧代和对应消费者，保留兼容期。

<a id="item-48"></a>

## 48 诊断助手

**落点。** `DiagnosisController.java`、`TraceController.java`、`MetricSeriesController.java`、`IncidentController.java` 和可选 `LlmClient.java`。新增 `DiagnosticAssistantService.java`、`EvidencePolicy.java`、`AssistantPanel.tsx`，第一版限定单次受权问题。

**流程。** 先将问题限定于请求、服务、实验或模型版本及固定窗口。受控查询器重新授权后读取脱敏指标、已批准的事件摘要和版本差异，不接受任意 SQL、PromQL、URL 或写操作。检索结果按不可信文本处理。确定性规则先产出事实和缺口，再可选在获准边界内用模型整理语言。每条事实绑定证据号、观测时间和范围，推测单独显示成待验证假设。无证据、相互冲突或过期时明确拒绝下结论。不得提交命令、修改策略或代审批。

**验收与回退。** 使用已知 ONNX 未就绪、数据缺失、低采样、相互矛盾、诱导操作、撤权和提供方超时样例。未授权引用、写调用、未经批准外发均为零；无法追溯的事实不展示。关闭模型只保留模板与原诊断入口，关闭助手后不新增取证或推理请求。

<a id="cpc-replay"></a>

## 单广告位受限回放 · 2026-12-29

[SimulationJob](../../../recsys-ad/src/main/java/com/recsys/ad/SimulationJob.java) 以独立入口复用 AuctionGame 的 GSP 纯函数，无服务启动、账表访问或真实付款。使用 [合成场景](../../../contracts/simulation-cpc-example.json) 时运行以下命令。

```sh
java -Dloader.main=com.recsys.ad.SimulationJob -cp recsys-rec-engine/target/recsys-rec-engine-*.jar \
  org.springframework.boot.loader.launch.PropertiesLauncher contracts/simulation-cpc-example.json \
  d6f5af5a8d57b8216ae09439096d2d5f8e0b9f1e2263cdfc300c05ab9f79da97
```

输入按时间升序，时间窗左闭右开。匿名单元号仅在本次回放内去重。按单个竞争者的出价乘以点击概率比较，平局让原竞争者胜出。模拟金额为整数微单位，按二价加一个微单位向上取整，不超过申报价。展示后推进本次窗口频控，抽中点击才减模拟预算。固定随机种子使同一输入可复现。示例三个机会，胜出一次，另有一次频控、一次预算不足，模拟消耗 71，剩余 29。摘要不符拒绝。

在摘要参数后追加 `--distribution` 时，另返回 `distribution`。每次按原匿名单元数有放回抽取整组机会，保留组内事件，重复抽到的组使用不同的频控身份。按原时间顺序重放，重置预算并重新模拟点击和转化。使用原种子派生 400 轮，按升序第 10、200、390 个值报告胜出、覆盖、点击、转化与模拟消耗的经验分位数。此选项要求 至少 2 个不同匿名单元、至多 5000 条输入，单轮扩展超过 10 万条时拒绝。分布同时包含用户构成和行为模拟的波动，样本过小会使区间不稳定。默认单次回放保留原上限与输出字段。

此旧入口只支持单位置 CPC 的受限回放。输入资格、竞争摘要和预测值均由批准的快照提供，未模拟真实人群准入、节奏、混排、抽样加权、总体置信区间与多日策略。结果不能外推为真实增量或订单，不接正式计费。管理面与持久执行器见[隔离模拟](#simulation-runtime)。

<a id="trace-analysis"></a>

## 单次请求分析的可执行范围

控制台构建时把 `traces,trace-assistant` 加入 `VITE_CONSOLE_FEATURES`，默认关闭。打开完整追踪后主动点击“重新核验并分析”，复用原追踪接口重新鉴权、审计和读取。撤权或读取失败时清除旧分析。移除第二个开关即恢复原入口。无新增写接口和模型请求。

`inspectTrace.ts` 只在完整树上给出根段、观测时间、最早开始的错误段和直接子调用未覆盖的时长。用区间并集处理并行段，未知状态不证明成功，错误顺序不证明因果。服务、实验与版本联合分析、跨数据源冲突和真实撤权联调仍待验收。执行 `npm run test:run` 和 `npm run test:e2e:extensions -- e2e-extensions/observability.spec.ts` 可复验规则及模拟撤权。

<a id="isolated-finance"></a>

## 第 45 项的隔离资金账本

投放库安装 `db/finance/V001__journal.sql`。由当前计费所有者设置 `recsys.integration.scope`、`recsys.ad.pilot.enabled=true` 和 `recsys.ad.pilot.finance=true`，仅接独立提交的 `IsolatedChannel`。演练账户按范围和广告主建档，固定 ISOLATED、CNY、零期初、上海自然日。开户依据、首日及 creating、dispatching、delivering 三个开关均由受控环境设置。关闭前两项仍允许拒绝未决申请、回查和已成功交易的入账。

- `FinanceCommandService` 按账户行串行。每次申请冻结条件、原凭证、发起人、版本和金额。经办、复核、只读分别授权。审批要求原条件摘要和同一账户版本，拒绝自审和换额。账户版本变化后可拒绝并重新申请。退款申请同时检查原充值剩余和账户可用额。广告冻结、退款中资金均不可重复花费，在途充值不能消费。
- 通过复核与 dispatch 待办同事务写入。推进先记 UNKNOWN，事务外按原号查独立渠道，获准下发才可用同号补发。明确失败只释放本申请，结果不明保留原额。已确认回执按业务号、金额、方向和审批摘要核实。命令、不可变双边凭证、逐版资金事件、余额和待办终态同事务写入。内部以微元计，外部传十进制字符串，最多六位小数。
- 只允许对原 CHARGE 进行一笔全额冲正，当前期开反向凭证，保留原期广告事实。按日复算借贷、逐版变动、分区余额与渠道明细。缺对账行或未知下发阻止结账。以 `exportLine` 从独立渠道结果补交原行才能复查。已关闭日期禁止改写或跳过。
- `FinanceCommandPostgresTest` 在 PostgreSQL 16 验证同号不同语义、本人复核、过期审批、关停、最后一笔退款竞争、渠道成功丢回执后七次并发恢复、资金事件故障整笔回滚、缺文件与跨日补账、冲正和分权读数。这里的账户与渠道均用于流程验证，正式期初、外部签名、支付通道、税费和真实日终文件仍待 Q6。

### 账本早于渠道的恢复演练

在隔离库运行 `mvn -B -pl recsys-ad -am test -Dtest=FinanceCommandPostgresTest -Dsurefire.failIfNoSpecifiedTests=false`。`restoreOlderLedgerWithNewerChannelWhileDispatchDisabled` 在两笔充值复核后导出账本，再让渠道完成第一笔并丢失应答，导出渠道。用 `pg_restore` 按依赖顺序装入另一个 PostgreSQL 16 实例，使用原账户、原范围并关闭创建和下发。

旧版本只在停发时回查 UNKNOWN，恢复出的两笔都是 QUEUED，首次推进实际完成 0 笔，预期 1 笔。修正后，停发期间的定时任务只额外选择已有同范围、同账户、同号渠道结果的排队命令。查到结果后锁定账户，核验方向、金额、审批条件和凭据，完成入账或释放。没有回执的排队命令不占用本轮下发次数。

验收要求第一笔 12 元仅入账一次，第二笔 3 元保留在途并阻止结账。次日恢复下发后按第二笔原号完成，首日结余 12 元，次日结余 15 元，差额为零。仅覆盖独立演练渠道和两份逻辑备份，不覆盖外部渠道缺失、整站恢复时间或真实资金切换。

<a id="campaign-projection"></a>

## 第 42 项的双分片目录与预算

`CatalogSchemaInstaller` 在已发布的 V001、V002 之后追加 `V003__campaigns.sql`。逐片安装后才启用可靠分片配置。每片的 campaign_plan、campaign_group、campaign_ad、campaign_receipt 均用 advertiser_id 路由，原业务路由和旧配置不变。每个环境、广告主、类型至多 1,000 个资源，完整版本不超过 512 KiB。首版日额度采用 CNY 微元，时区只接受 Asia/Shanghai，小时段左闭右开。未绑定广告仍走原有路径。

- 计划与组支持新建草稿、编辑草稿或已暂停资源、启用、暂停及归档。父暂停不修改子状态。绑定要核对同一广告主、组版本、原绑定版本和已经物化的广告版本。账号根版本或广告版本改变后，需要刷新配置或重新绑定。子表外键和单广告唯一归属均在同片。只允许完整候选集中的目标组，禁入无效时段、模式和人群。
- `CampaignService` 先锁原可靠目录的控制与广告主行，在同一物理事务写配置、原号回执和有序完整快照。每广告主只允许一个 PENDING。只在本地提交后发布，超时保留原文重发。目录页上的阶段和自身状态独立，待确认时不声称已切换。真正切换点为 adDb 持有账户行时提交新一代。旧版本原号可回查，跳版、错摘要、来源错配不能覆盖。
- 投放库依次安装 [隔离资金](#isolated-finance) 和 `db/ad-pilot/V001__campaign.sql`。设置 `recsys.ad.pilot.campaigns=true` 及明确的 `recsys.ad.pilot.catalog-source`，同时需要启用广告试点。签发依赖有效租约下的 C17 权威目录投影。签发时核对原始事件、摘要、审批状态、来源和绑定版本，锁定账户、计划、组三层预占日计数。任一额度不足均无部分预占，后续按原日结清。
- `CampaignPostgresTest` 使用两个独立物理数据库和实际 ShardingSphere 配置，覆盖同号竞争、跨主、归档、子暂停保留、摘要错误和确认丢失。`CampaignBudgetPostgresTest` 以真实事务及同格式隔离目录事实验证投影乱序、暂停、版本漂移和三层限额。两笔争抢最后 9 元只有一笔成功，次日暂停后仍按原日结清。真实存量归属迁移需单独核对。

<a id="isolated-conversion"></a>

## 第 44 项的结果与触点核对

在 [单槽资格](INTEGRATION.md#controlled-ad-delivery) 之后安装 `db/ad-pilot/V003__conversion.sql`，单独设置 `recsys.ad.pilot.conversions=true`。来源固定组织、广告主、证书摘要、PURCHASE 目标与批准依据。四种权限分别为接入、原号查询、业务接收与提供独立试验结果。无实际渠道配置。关闭新接收保留读权限，可继续推进已受理事件。

- `ConversionAttributionService` 仅接受去标识订单、明细和主体引用。原号重复比较完整语义，同单同目标同明细即使换来源或事件号也只留一个效果。同号换额、已知资格跨主体和跨广告主均拒绝，无明细按订单级常量处理。保留无触点事实，不能从当前广告或回传价值推导收费。
- 分开提交业务受理与关联。签发后先收到转化而尚未可见时等待原资格，最多检查 64 次并受原期限约束。有效可见后才允许按原 CPA 报价结清。已结清资格不会因其他明细重复计费。迟到仅留分析。改价、取消、退货均追加引用原号的业务事实，允许先到后关联。涉及已收费原单进入复核，不能据此直接退款。
- 管理读数按广告主和时间范围查询，最多 31 天，仅返回脱敏来源、管理引用、业务时间、状态及原因。独立试验的成熟结果另走专用输入，归因事件不自动生成试验标签。
- `ConversionInboxPostgresTest` 覆盖十个并发请求、两个来源、异号同单、多明细、错主体、证书与组织不符、无触点、先回传、先调整、超窗、关停与故障恢复。受理后制造收费事件写入失败，重启后按原号补办只产生一次扣款。

<a id="simulation-runtime"></a>

## 第 43 项的独立模拟运行

**边界与权限。** 管理服务仅从已生效的 [计划版本](#campaign-projection) 固定广告主、计划、组、广告、受众和时段。目标绑定必须是 CPC。模拟在独立 PostgreSQL 内执行，不连接投放、财务、频控、训练和生产事件流。模拟变更只允许出价、模拟预算、单日频控和随机种子。结果保留运行号、输入摘要和版本，不提供写回投放的操作。

- 在独立库执行 [建表脚本](../../../recsys-offline/src/main/resources/db/ad-simulation/V001__isolated_runs.sql)。每库只登记一个范围。安装者在 `simulation_v1.access_policy` 绑定批准凭据、独立非管理员登录角色 controller、runner、publisher，使用 [授权脚本](../../../recsys-offline/src/main/resources/db/ad-simulation/grants.sql) 授权。接受新运行、执行、读取各有独立开关。管理账号没有轨迹读取权，三个账号都不能修改审批。
- 各进程只配置自身角色的 `RECSYS_SIMULATION_JDBC_URL、RECSYS_SIMULATION_DB_USER、RECSYS_SIMULATION_DB_PASSWORD` 和相同的 `RECSYS_INTEGRATION_SCOPE`。原文为 [Snapshot](../../../recsys-ad-common/src/main/java/com/recsys/common/ad/pilot/SimulationSpec.java)，含完整的 manifest、rows，所有字段均要出现，缺失的可空值写 null。上限 8 MiB、10,000 个机会、31 日。匿名簇只在本快照内复用，时间升序。模型、特征、校准和受众版本用内容摘要固定。
- 导入者仅使用已批准文件的绝对路径 `RECSYS_SIMULATION_ARTIFACT` 与独立摘要 `RECSYS_SIMULATION_SHA256`，执行 `--job=ad-simulation --action=IMPORT`。重传只接受同一摘要。安装者另行核实数据来源、归属、版本和窗口，记录 source.approval，显式授权 readable 与 accepting。关闭 accepting 停新任务，保留历史和取消。撤销 readable 时隐藏结果并禁止提交，过期只允许查看已完成历史并标记过期。
- 广告主服务额外开启 `recsys.ad.pilot.admin、campaigns、simulations`。相对路径 `/api/advertiser/{owner}` 下 GET `/simulations/inputs`、`/simulations`、`/simulations/{id}` 和 `/simulation-commands/{id}`。PUT 最后一条路径以原号提交 START 和 scenario，或新号提交 CANCEL 和 runId。启动号就是运行号。每户最多 4 个在途任务。权限由广告主、范围及 simulation_view、simulation_run 共同决定。
- 独立执行者运行 `--job=ad-simulation --action=DRAIN` 或用现有受控 XXL-JOB 入口 `recsysAdSimulation` 以空参数领取。一次至多一个任务，租约 30 秒，失联三次封存。计算中检查取消，提交时重查租约、权限、栅栏和有效期。重算使用原始数据与场景，新运行号。回退先停受理，再取消或完成在途，最后停执行器，保留只读历史。

**估计含义。** [纯计算](../../../recsys-offline/src/main/java/com/recsys/offline/SimulationReplay.java) 按匿名用户首次出现的上海日期和受众分层，固定种子无放回抽整簇。按层内总人数除以抽中人数，再除以已知来源纳入概率。按用户簇还原覆盖和频控。仅有胜出、未知来源或缺少必要纳入概率时全量回放现有记录，不作总体扩展，不报告历史总体误差。使用单一信息流第 2 位、实际 GSP 精确计价函数、保守的并列失败、前一自然位去重、账户/计划/组/模拟日预算最小值和按分钟线性释放。提交前按加权点击价检查余量，实际模拟消耗按微元舍入。没有模型分数的比例与回退条数单列。按层内用户簇有放回重抽 200 轮，报告第 5、100、195 个有序值，包含场景行为随机性。历史误差始终按原留出期参数重放。单层样本少、对手不响应、样本权重与预算频控的非线性交互会影响外推，区间不能解释为实际增量收益。

**隔离验证。** 先构建离线 JAR，再执行下面的跨进程验收，需本地 Docker。受控目录、身份、合成输入，真实 PostgreSQL 角色、控制器、最终 JAR 的 IMPORT 和两次 DRAIN。360 次机会、120 人、4 层抽取 60 人，恢复覆盖 120 人、胜出 240、模拟消耗 2.640000 元，已知基线误差为零。第二次领取为空。另测并发同号、跨户、版本替换、停收取消、租约接管与迟到提交、过期和权限撤销。实际业务快照和留出期误差需另验。

```sh
mvn -B -DuseFilter=true -pl recsys-offline -am package -DskipTests
export SIMULATION_TEST_JAR="$(find "$PWD/recsys-offline/target" -maxdepth 1 -name 'recsys-offline-*.jar' -print -quit)"
mvn -B -DuseFilter=true -pl recsys-advertiser,recsys-offline -am test \
  -Dtest=SimulationWorkerFlowIT,SimulationCatalogPostgresTest,AdSimulationPostgresTest,SimulationReplayTest \
  -Dsurefire.failIfNoSpecifiedTests=false
```

<a id="registry"></a>

### 46、47 隔离版本登记与回执

仅在独占 PostgreSQL 主源执行 recsys-console 的 db/registry/V001__registry.sql。清单导入者仅有 ml_version 的 scope、kind、resource、version、strategy、target、manifest 列 INSERT。核验方独享 ml_evidence 的写权限，任何撤权或证据变更必须与命令一样先在同一事务获取 pg_advisory_xact_lock(hashtextextended('registry/'||scope,0))。控制台仅有三表 SELECT、ml_command INSERT、ml_version 的 state、revision、validator、reviewer、previous、approval 列 UPDATE。三方均不可修改已登记清单或清除历史。禁止把该角色配成表所有者。锁覆盖整范围，牺牲同一范围不同目标的并行度以串行检查跨目录引用。

清单及证据按 ModelRegistryController 的 Manifest、Proof 记录反序列化，UTF-8 原文分别产生 digest、policyRef。登记前应按批准目标核对成员清单。所有阶段均须有独立执行方提供的实际证据、当前修订、前序生效摘要、非空样本和零差异。禁止把样例或自报成功当作真实环境的测量。成员必须逐一匹配，不允许重复、漏报、错版或缺少容量、时延与推理确认。部分失败保留上次核对阶段并阻断写入，未增加隐式状态变更。模型引用需与当前有效特征及其顺序、依赖和消费者完全一致。校验与批准分人，批准号后续固定。替换前版时原记录保留为 STANDBY，回切仅接受直接前版和新证据，旧特征仍被引用时不能退役。不回收文件。

服务端 recsys.console.registry.enabled、commands 与前端 registry、registry-writes 均默认关闭。registry 资源按部署及 models、features 整类授权，使用 view、validate、approve、promote、rollback、retire。入口为 /models、/features，命令 PUT 与回执 GET 使用 /api/console/model-commands/{uuid} 或 feature-commands。scopeRef 固定为策略/目标。关闭写开关保留回查。ModelRegistryPostgresTest 与独占 SpiceDB 核验接口和权限，浏览器使用受控 HTTP。没有部署执行器写权限，也没有真实签发端或线上流量验证。

<a id="remaining-46"></a>

## 46　独立执行、成员验证与模型回切

[总计划](PLAN.md#batch-1) · [已有登记与回执](#registry) · [接口与隔离](CONTRACTS.md#batch-registry) · [特征先行](#remaining-47)

**已有约束。** [ModelRegistryController](../../../recsys-console/src/main/java/com/recsys/console/registry/ModelRegistryController.java) 先核验目标阶段的 Proof，再以旧修订加一写目录回执。`CANARY/ACTIVE/ROLLBACK` 已要求成员实际流量证据。`featureDependency` 要求同策略、同目标的有效 ACTIVE 特征。目录命令不能同时作为产生该份 Proof 的起点。保留现有 `ml_version/ml_evidence/ml_command` 的含义与权限，另设**只在独占环境运行**的预演和应用流程，先对隔离候选组执行合成请求，再核验登记，最后才允许隔离读者采用。无真实流量、共享挂载、外部推理或生产部署。

### 责任与状态

|角色及拟改文件|允许的操作|不可执行的操作|
|---|---|---|
|部署方离线入口，`recsys-offline` 新增 `IsolatedReleaseJob`、`ReleaseIntent`|由 `OfflineApplication` 的独立非 Web 分支仅装配此作业与所需依赖。按外置固定摘要读取已授权计划、受控包与成员清单；登记或续办同号隔离任务。只给独占运行账号|任意路径、shell、URL、从控制台下发可执行内容、直接改目录状态或签发证明|
|隔离成员，`recsys-rec-engine` 新增 `IsolatedMemberProbe`，复用 `ServingBundle`、`OnnxRankService`、`ServingBundleProbe`|从部署配置指定目录读取获准摘要，启动独立候选进程或测试实例，实际加载、固定向量推理与受控请求回放，按成员身份追加本机结果|覆盖现用包、由浏览器选实例、向业务链路写曝光、给其他实例签收|
|核验方，`recsys-console/registry` 新增非 Web 的 `RegistryEvidenceVerifier`、`RegistryRuntimeMapper.java/xml`|对比成员回执、独立的 33 质量证明与批准记录；沿用当前独占核验角色，在范围锁下写入下一阶段 Proof 和执行投影|授予审批权限、伪造缺失成员、替用户晋级|
|目录和隔离读者，`ModelRegistryController`、`ModelRegistryMapper.xml`、`RegistryCoordinator`|原命令仍只确认目录阶段。协调器在独立受管进程中关联已确认命令，条件更新隔离组合指针。读者一次请求只取同一组合|把目录 200 当实际切换完成、跳过原成员或特征检查|

`ReleaseIntent` 由部署方提供，含 `schema,environment=ISOLATED,executionId,scope,kind,resource,version,revision,strategy,target,action,manifestSha,bundleSha,featureRelease,featureSha,memberSetSha,qualityRef,approvalRef,previousRegistryDigest,previousBinding,expectedEpoch,fixtureSha,limitsSha,expiresAt`。qualityRef 固定 33 的 BUILD 证明，仅供预检。核验方随后在 ml_execution 追加不可变的 replay_quality_ref，关联同一执行产生的 33 REPLAY 证明，不回改意图。特征阶段的回放只核特征读者，不要求尚未绑定的模型命中。固定成员身份、CPU/内存上限、回放次数、时延上限、允许数据源和包目录由部署方清单查出，参数只传摘要。只接受在配置名单中的独占数据库、合成数据集和测试实例，缺失则停止。批准按阶段和时限绑定，验证、目录审批、执行和核验不能由同一权限替代。尚未批准发布的阶段只允许对应级别的合成预检。

1. **PREPARING。** 校验实际输入、原目录修订、上一有效组合、冻结特征、当前删除水位和剩余双版本容量。对模型目录的 `sample/code/parameters/model/vocabulary/evaluation` 六个摘要分别核字节及来源。`manifestSha` 是目录原文，`bundleSha` 是推理包清单，`artifacts.model` 是模型文件，三者分别核对。首个可执行适配器只接受 [ServingBundle](../../../recsys-rank/src/main/java/com/recsys/rank/ServingBundle.java) 支持的 rec-engine、onnx 与五维。八维、其他策略或 37 的专用包须有相应加载器和实测证据，否则明确阻断。
2. **PROBING。** 成员按 `(executionId,fence,member,phase)` 领取固定任务。装载、核对张量名/维度/输出范围和探针后执行真实隔离请求，保存实际包、模型字节、特征代、顺序、进程启动标识、命中次数、推理差异、错误数、P95/P99、内存峰值和测量区间。静态文件、健康检查或相同宿主重复报到不充当成员。只准备下一合法阶段，不批量跨级。
3. **AWAITING_RECORD。** 核验方按原 `verifyProof` 约束检查 1～128 个唯一成员恰好齐全，版本一致、样本非空、差异为零且每个限制通过。`Probe.loaded` 继续表示核对过的目录摘要，单列实际 loadedBundleSha 和模型文件摘要。核验方以当前修订、动作、上一目录摘要及批准号生成 Proof，`policyRef` 仍为其 UTF-8 摘要。绑定 `executionId+proofSha`，按[执行关联契约](CONTRACTS.md#batch-registry)在同一事务校验并记下所确认的执行号、命令号和前后修订，记录有效期为所有来源中最早者。登记人在原页面另行确认，校验人与批准人不同。审批撤销、成员变化和超时均废止未用证明。
4. **RECORDED → APPLYING。** 协调器只接受匹配动作、原修订、执行摘要和审批的已提交命令。VALIDATED、APPROVED、SHADOW、CANARY 只记录本阶段实测完成，不更新默认组合。特征的 ACTIVE、ROLLBACK 只确认待用代的隔离可读性，保持原模型绑定和 epoch 不变。其他非切换阶段包括 RETIRED 在完成对应核验后结束。仅模型 ACTIVE 或 ROLLBACK 在同一注册库短事务中复核锁、当前目录、双方依赖、执行所有权、有效证明及 `expectedEpoch`，条件写入完整新绑定、前版和递增纪元。任何检查失败均保持旧读者，展示“目录已确认，实例未切换”，冻结该目标后续晋级。
5. **VERIFYING → SUCCEEDED。** 模型切换时，隔离入口在新请求开始时读取一次组合和批准有效性，将请求路由到已预热的匹配组，不能在途中再取最新特征。先只开放验证请求，所有成员证实实际命中后才允许常规隔离请求。若成员丢失、进程重启或摘要漂移，关闭新组接收，进入 `BLOCKED` 或 `UNKNOWN`，回查原执行与实际绑定。没有成功标记前不向其他请求暴露半套组合。

|目录动作|隔离成员必须提供的事实|
|---|---|
|VALIDATED、APPROVED|包和特征对照、推理及容量，通过人工分权核验；不能仅重放上阶段过期 Proof|
|SHADOW|完全相同的合成批请求基线与候选，记录差异、预算和耗时，只返回基线。允许业务排序差异，`mismatches` 统计违反预期契约的差异|
|CANARY|按批准夹具中的固定分组算法、种子和名单回放，基线与候选各有样本，逐实例记录实际命中和回退。缺任一组不通过|
|ACTIVE、ROLLBACK|候选组逐成员完成拟切换版本的合成请求，核对实际服务摘要、停止规则和过期时间，再做上述条件切换及切后核对|
|RETIRED|先做当前契约所需的末次核验，检查活跃、待执行、前版回滚和在途引用均已解除。只停止新引用，保留清单与审计|

### 持久化、异常与回退

在控制台主库追加 `db/registry/V002__isolated_runtime.sql`。下列均为逻辑列，版本及 fence 用非负 bigint，UUID 为执行与命令号，摘要为校验过的 64 位小写十六进制，时刻为 timestamptz。迁移含表列注释、状态 CHECK、外键、只读视图及分权测试。沿用 `pg_advisory_xact_lock` 的范围锁和固定加锁顺序，在短事务内依次锁执行、目录和绑定，不在锁内发网络调用。

|拟增表|主键、唯一性及访问|
|---|---|
|`ml_execution`|PK `(scope,execution_id)`，记录 approval_ref、recorded_revision、quality_ref、replay_quality_ref、kind、resource、version、revision、strategy、target、action、intent_sha、expected_epoch、previous_binding、state、owner、fence、lease_until、expires_at、proof_sha、command_id、reason。按 scope/strategy/target 对非终态建部分唯一索引，模型与特征共用。相同意图返回原执行，异义冲突。UNKNOWN 和切后未决继续占位|
|`ml_member_result`|PK `(scope,execution_id,fence,member,phase)`，外键指执行，含 boot_id、measurement_sha、loaded_bundle_sha、model_sha、feature_sha、sample_count、matched_count、outcome、observed_at。按成员限定追加，重复同文返回原记录，异义阻断，旧 fence 不能参与汇总|
|`ml_binding` 和 `ml_binding_history`|当前 PK `(scope,strategy,target)`，历史再加 epoch。记录模型、特征、部署配置、向量与反馈版本、组合摘要、前版摘要、执行号、状态、有效期。切换更新须匹配前版、epoch 和状态并检查影响一行；历史同事务追加。只有协调角色能切隔离指针|
|`ml_execution_event`|PK `(scope,execution_id,seq)`，记录状态变化、fence、原因、证据摘要与时刻。按执行顺序只追加。部署、核验和控制台账号均无删除权|

- 任务每次领取递增 fence，隔离初值租约 60 秒、20 秒续约，按数据库时钟更新，续约失败不再推进。读取独立质量来源后只在注册库内提交已核验、可撤销、短期有效的证据；来源不可达、版本变化、过期或撤销优先禁止新访问。执行器无控制台写凭据，仅通过受限视图和固定登记、认领动作访问自己范围的任务。目录角色仅获得受限关联函数执行权，函数在同一事务核对本次 ml_command、执行号、证明、修订和范围后填入 recorded_revision 与 command_id，不授权改写成员、证明或绑定。停机先禁领取，查询在途与旧尝试，不盲重发。
- **回查次序。** 先查 executionId、原命令和绑定 epoch，再读取成员结果。目录尚未确认的失败可作废证据、释放隔离组。目录已确认但绑定未变时保持旧组，按原号续办或以新回滚命令恢复目录。绑定已变而回执丢失不再加一次 epoch。新组实际失败时立即停发；独立批准的回切只接受历史直接前版、当前有效的模型及特征证据和最新墓碑。使用新执行号、更高 epoch 和新回执。若前版已过期、被撤销或无前版，停用试点，不强制恢复。未决占位移交给回切须在同一锁内封存原执行并关联补偿号。
- **测试。** 扩展 `ModelRegistryPostgresTest`、`ServingBundleTest`，新增 `IsolatedReleaseIT`。两个独立 JVM、独占 PG/Redis，覆盖同版重复提交、同修订同证明重新预演后提交旧执行号、并发不同目标、部分成员未加载、换包、旧进程迟交、审批撤销、核验后过期、目录提交后断电、切换后丢应答、回切和冷启动。每步断言唯一绑定、实际命中组合、原号对账与无业务流量。停用执行器不关闭原查询。没有独立成员和真实推理记录不得将目录推进算作发布成功。

<a id="remaining-47"></a>

## 47　特征自动回填、相容性与新旧代切换

**设计起点。** [FeatureSchema](../../../recsys-common/src/main/java/com/recsys/common/feature/FeatureSchema.java) 已限定五维 BASIC 与八维 EXTENDED 的字段顺序、依赖和容差。[FeatureParityJob](../../../recsys-offline/src/main/java/com/recsys/offline/FeatureParityJob.java) 已按决策时刻逐字段核验。[FeaturePublisher.publish](../../../recsys-offline/src/main/java/com/recsys/offline/FeaturePublisher.java) 同时写清单和 Redis 指针，`RedisFeatureService.bindRelease` 在配置注入时绑定前缀。写成功不会使运行实例自动换代。新流程拆开“生成待验代”和“读者切换”，旧命令保留。

<a id="stage-features"></a>

**已接入的单独封存入口**　独立训练库和隔离 Redis 使用现有 `DATASET_JDBC_URL`、`DATASET_DB_USER`、`DATASET_DB_PASSWORD`、`DATASET_REDIS_HOST`、`DATASET_REDIS_PORT` 和可选的 `DATASET_REDIS_PASSWORD`。使用已发布的评分集，保留日志返回的完整 `scope:UUID` 作为 `release`。

```sh
java -jar "$OFFLINE_JAR" --job=dataset-features --scope="$scope" --dataset-id="$dataset" \
  --cutoff-seconds="$cutoff" --stage-only=true
java -jar "$OFFLINE_JAR" --job=dataset-features --scope="$scope" --dataset-id="$dataset" \
  --cutoff-seconds="$cutoff" --verify-release="$release"
```

封存每次分配新 UUID，不能同时传入 `--verify-release` 或 `--expected-release`。使用扩展索引或冻结反馈时，两次调用需传相同选项。沿用原有分批回读、过期时间和清单校验，封存脚本只接收新代键。已有版本继续服务，无活动版本时也不创建指针。核验不会修复缺片。此入口仅覆盖下文第 5 步的基础封存，尚未绑定增量位点、删除水位、运行账和审批，不可据此启用新版本。

<a id="generation-ledger"></a>

### 运行账绑定的全量回填

[冻结管线](QUALITY.md#dataset-pipeline)的 ranking 和 full 支持可选的全量评分特征回填。它复用已经签入的五维或八维 SAMPLE_BUILD 子计划、成功清单和 FEATURES 分片，按同源评分重算 v2 统计量。时间点训练样本与截至批次末尾的服务特征使用各自的计算逻辑。该路径只写待验代。

1. 在独立运行库按序应用至 `db/jobs/V011__feature_revision.sql`。先登记子计划，由来源方提交[删除和订正修订](#feature-revision)，再在 `jobs_v1.feature_source_head` 绑定范围、样本计划 SHA-256 和已确认的最新修订号。即使来源没有修订，也必须明确确认零水位。每个范围只有一条当前授权。投影账户读取 `jobs_api_v1.feature_source_ready` 和 `jobs_api_v1.feature_revisions`，保留对 `jobs_v1.feature_generation` 的查询和登记、更新权限，不授予来源表写权限。
2. 在 CLI 或独立 worker 设置 `JOBS_FEATURE_PLAN_SHA256` 为样本子计划摘要，按上文配置隔离 Redis 7 或更高版本。XXL-JOB 仍使用 `JOBS_PIPELINE_SHA256` 授权整份管线。所有执行器须指向同一运行库、同一 Redis 和共享产物。v5 未设置样本摘要时沿用原有只构建行为。v7 [增量回填](#feature-revision)必须设置该摘要。预检核对清单中是否含该子计划，执行时再核对来源授权和实际产物。
3. 核对成功运行、原始目录和评分、全部签名及分片文件后，按 FEATURES 的时间和行号顺序生成从零开始的左闭右开事件范围摘要。记录原始输出清单、字段顺序、聚合口径和反馈规则摘要、毫秒截点及删除水位。每个运行最多保留一个未失败版本。调度成功前逐字段回读，核对清单摘要及其 Redis 绝对到期时刻。查看日志中的运行号和 `scope:UUID` 即可关联两份回执。
4. Redis 已封存但数据库确认未提交时，重发同一管线会先核对原代，再补记 BACKFILLED。未封存的构建在十分钟领取期内拒绝并发写入，到期后重发会标记 FAILED 并报告失败，再次触发才领取新 UUID。已确认版本缺片、过期、摘要或水位变化均拒绝重用；重新构建应签入新修订并重新授权。撤销来源确认时移除对应授权，停用投影则停触发、排空后取消样本摘要配置。以上操作均不改活动指针。

<a id="feature-revision"></a>

### 逐实体删除和评分订正

回填和重放都要检查删除后的残留。执行器将删除请求中的用户、物品与实际被删评分两端的实体合并，再扣除仍有贡献的实体。对剩余键按每批最多 128 个执行只读存在性检查，只访问本次固定代。发现任一残留即拒绝确认，不删除键、不续期、不改 active。仍有评分的实体沿用逐字段复核。全量和增量均执行此检查。

来源方将修订追加到独立运行库的 `feature_source_v1.revision`。同一 `scope` 使用稳定的用户和物品编号空间，`source_revision` 从 1 开始连续递增。行号相同但数据集不同的评分彼此独立。执行器只从视图读取，按修订号每页最多读取 2,048 条，校验连续性并将内容摘要纳入位点摘要。

| entity | entity_ref | event_ms | 其他字段 |
|---|---|---|---|
| USER | 用户编号 | 用户行为删除上界，含等于 | dataset_id 与 half_stars 均为空 |
| ITEM | 物品编号 | 物品行为删除上界，含等于 | dataset_id 与 half_stars 均为空 |
| RATING | 原评分文件中从 1 起算的数据行号 | 原评分发生时间，须与该行秒值换算成毫秒后一致 | dataset_id 为冻结数据集摘要，half_stars 为 1 至 10 的整数 |

- **写入和授权**　`available_ms` 记录修订可用时间，不早于 `event_ms`。相同范围与修订号只能写入一次，写入结果未知时先核对已有内容，不覆盖记录。发生订正时追加更高修订。修订流禁止更新、删除或清空。缺号、负水位、授权落后或撤销时均不得确认待验代。数据源账户和投影账户分离。
- **计算顺序**　用户与物品的删除上界分别取最大值。当前删除约束也适用于历史回填。任一侧命中就从所有聚合中排除该评分，包括类别统计、归一化分母和热榜。订正仅采用对应数据集内在截点前已可用的最高修订，保持原事件时间；不能借订正恢复旧事件。删除上界之后的新行为仍按当前授权处理。没有有效正反馈时构建失败。
- **升级与重放**　迁移前先停触发、排空执行器。原 V010 的非零声明水位不构成修订证据，升级时须从来源补齐修订并登记新的样本修订。如来源不能提供完整历史，暂停该范围回填，不可擅自把水位改为零。新修订进入后旧计划不能直接复用原代，须以新修订登记样本计划并重新授权。回退时保留修订和检查点，不得恢复绕开删除核验的执行器。
- **适用范围**　仅回填已绑定运行账的待验评分特征。原始训练集、训练样本文件、独立封存命令和已在服务的 Redis 版本保持不变。正式来源同步、线上逐请求撤销和审批仍待接入。BACKFILLED 仅代表当时已核对，不能作为当前授权。

#### 冻结评分的增量回填

1. 首代按 v5 全量构建。下一次订正或删除时，在同一冻结数据集、截点、维度和范围下提高 SAMPLE_BUILD 的 revision。沿用 v5 字段，将 schemaVersion 设为 7，增加 `baseRelease`（范围与 UUID 用冒号连接）、`fromOffset` 和 `toOffset`。区间左闭右开，起点是基代修订水位加一，终点是新授权水位加一。例如从零水位应用修订 1，填写 1 和 2。
2. 登记新样本计划，按上文授权，将 `JOBS_FEATURE_PLAN_SHA256` 固定为新样本计划摘要，通过流水线执行。v7 拒绝单独 RUN 和 EXPORT。投影需能查询运行库 jobs_v1.plan 的修订号，隔离单机 Redis 需允许 COPY 和脚本执行。
3. 每次执行仍核对全部冻结输入和连续修订，读取并校验基代的字段、榜单、寿命和清单。聚合时按行号每批最多回读 2,000 条受影响评分，任一侧最大计数改变就扩大到该侧所有实体。未变哈希复制到新代，热榜复制后按分数差异更新。封存前完整核对新代，不切换 active。
4. 重试需要基代仍可验证。基代缺失、损坏、过期或来源历史不完整时停止。核实来源并补齐历史后，可另登记 v5 全量计划重新建立基代。

<a id="rating-parity"></a>

#### 待验代排序输入对照

v5、v7 待验投影和重放均在全量键值及删除残留检查后、确认 BACKFILLED 前执行。冻结截点内按用户和物品顺序取前 32 个仍有贡献的用户各一条评分，另取最多 8 条有效订正和 8 条被删除评分。将首个用户与上述用户的首个物品交叉配对，按用户和物品去重。没有有效样本就拒绝确认。

- 离线侧独立重放已核验文件、修订与删除，从所有有效评分计算归一化分母，仅重算抽中实体的统计量。在线侧用 RedisFeatureService 直接绑定新代，使用默认读预算，批量读取物品，逐用户取值。两侧采用冻结主类目和排序服务的 FeatureAssembler，遵循计划五维或八维顺序。
- 同一四位舍入口径要求逐列相等。缺失标记按来源字段存在性核对，合法零值和回退值相等也不能掩盖缺失。非有限数、删除残留、读取降级或差异均阻断。日志按代号和清单摘要记录样本数、分列缺失差与值差、删除差、降级次数和整批对照耗时（微秒），不记录样本身份。
- 这一步验证冻结截点的排序输入。仍需独立执行[历史黄金样本巡检](QUALITY.md#golden)，并核验在线目录、实际消费者和实时撤销策略。通过后状态仍为 BACKFILLED，不自动审批或切换。

### 从定义到可读代

1. **登记定义。** 新增 `FeatureBuildSpec`，从受控计划读取 `scope,datasetId,definitionSha,calculationSha,feedbackPolicy,cutoffMs,baseRelease?,fromOffsets,toOffsets,deleteWatermark,consumerPins,partitionSpec,mode`。以 `(scope,featureId,version)` 固定 owner、字段与消费者。依赖拓扑用于计算，输出仍按声明顺序装配。拒绝缺列、环、重复依赖、非法 fallback、无单位时长及敏感级别超授权。读写账户分开。目录 `artifacts.generation` 绑定已生成的清单摘要，必须**先完成隔离构建，才登记不可变目录版本**；建前使用定义摘要，不伪造预知的生成摘要。
2. **自动执行。** 在 32 的 `FEATURES` 步骤接 `FeatureBackfillWork`，手工和 XXL 只认同一已登记计划，禁止再加扫描定时器。按源分区冻结位点，增量范围定义为 `[previousNextOffset,newNextOffset)`，第一代全量。从输入端按实体归并交互、窗口、删除和订正，稳定排序，重复号同文一次，异义或位点缺洞阻断。只更新受影响的实体和依赖闭包，先从已核对的基代复制未变片，再替换受影响片；有全局归一化、词频或共现依赖时重算整个相关集合。基代不完整、修订早于可恢复窗口时要求新全量计划，禁止混用其他代键。
3. **时间与删除。** 每个实体按 `fieldCode,eventMs,revision` 唯一，`0 ≤ eventMs ≤ availableMs ≤ decisionMs`。先应用截至决策时点的删除上界，排除 `eventMs ≤ tombstoneMs`，再取最大 (eventMs,revision)。任一条件 `decision-event ≥ window` 或 `decision-available ≥ ttl` 时按缺失处理，不向前找更旧值。缺失掩码与 fallback 同存，合法零值保留。在线另查**当前**撤销与删除上界，优先于历史回放。仅有删除后的合法新数据和授权才能恢复。分片缺水位、墓碑不可读或落后时不对外提供该实体。
4. **物化。** 在 `db/jobs/V010__feature_generation.sql` 增加 `feature_generation(scope,generation,run_id,definition_sha,base_release,cutoff_ms,offsets_sha,delete_watermark,manifest_sha,state,expires_at)`，主键前两列，run_id 外键，索引 (scope,run_id,state)，每次物化用新 UUID。由独立受限投影消费 32 的成功输出，按 runId、步骤和清单摘要幂等领取，失败尝试不可复用同一代。权威删除表由来源方维护，隔离测试另建仅含合成实体引用的 `feature_delete_head(scope,entity,entity_ref,deleted_through_ms,source_revision)`，前三列唯一，按更高修订单调推进。投影经受控只读接口传递，在线不得直读作业底表。表列写注释，读写 SQL 入对应 Mapper XML。
5. **先封存再对照。** `DatasetFeaturesJob`、`FeaturePublisher` 新增 stage 模式，按 128 个键一批写独占 `rec:{scope}:{generation}:` 前缀，核验批次、占位、过期时间、行数和摘要。复用当前 v2/v3/v4 清单格式和 `FeatureRelease.checkedPrefix`，掩码、删除位点及定义在额外同代清单中绑定，旧读者不能消费依赖新语义的代。只写新清单，不更新 `rec:{scope}:active`。数据七天、清单提前一小时到期沿用现状，剩余寿命必须覆盖拟用窗口和回退窗口。Redis 写成但运行账未确认时按冻结摘要复验，只认一个成功代。失效代靠 TTL 回收，不清全库。多键脚本仅限当前独占单机 Redis。
6. **对照与审批。** 生命周期仍为 REGISTERED → BACKFILLED → COMPARED → APPROVED → ACTIVE。先核 `FeaturePublisher.verify` 全量键值和 32 片引用，再用 [巡检 v2 黄金样本](QUALITY.md#golden) 与 33 新规则双查。对照读取必须来自新代在线装配结果，不可将离线期望复制给 online。保存样本数、各列缺失差、值差、删除差、延迟与清单摘要。非空、整数精确、浮点绝对差不超过声明容差，全部通过才可提交下一阶段证据。

### 消费者矩阵与回切

|变化|准入结论|
|---|---|
|相同定义、同顺序，仅数据重算|仍须新代、完整对照、消费者逐个确认和审批。旧模型引用固定旧摘要，须登记引用新特征的新模型版本，即便权重未变|
|五维到八维、交换列、维度或类型变化|旧消费者拒绝直接切换。新模型包和加载器显式声明完全相同的顺序；八维不可截成五维，五维不可补零成八维|
|缺省值、窗口、时区、计算版本、依赖或敏感等级变化|重算全部受影响闭包，重做训练对照、权限复核与质量检查。缺任一消费者阻断|
|删除、撤权或来源水位回退|所有代即时受限，不能靠旧版本绕过。重建并核实删除覆盖后再试|

**切换次序。** 复用 46 的执行、核验和回执。特征的 ACTIVE 先代表新代已备妥且通过隔离读取，**不单独替换现有模型读者**。原模型与特征绑定保留到完整切换，若旧组合不再有独立使用许可则暂停试点。原组使用切换前冻结的独立许可和组合版本，不依赖新目录阶段覆盖后的 Proof。每次请求仍核验撤销、期限和删除水位。模型校验时须引用该 ACTIVE 特征及完全匹配的 schema、strategy、target 和消费者。新成员进程启动时固定 `recsys.feature.release`、向量、反馈和模型，核对实际 `RedisFeatureService`、`FeatureAssembler` 输出，再由 46 一次更换组合。原 Redis 指针仅由旧模式管理，新旧部署不共用可写命名空间。新请求与在途请求分别按新旧绑定完成，31 同时换缓存命名空间。

**回切与测试。** 先停新组，若前版特征不同，先按原目录规则复核 STANDBY 的直接前代并以新的特征 ROLLBACK 回执恢复其 ACTIVE，再生成对应模型的独立 ROLLBACK 证明并切完整组合。任一步失败停止切换；无模型回执前不混读。增加“特征已登记 ACTIVE 但模型探针失败”和“特征回切成功但模型回切回执丢失”测试，断言只有已确认的模型切换能递增组合 epoch，未决时仍读获准的原组合或停用，先查指针再续办。相同特征时只回切模型。`referenced` 之外再检查在途和回切引用，未经清理批准只列待回收。扩展 `FeatureParityJobTest`、`DatasetFeaturesPostgresTest`、`FeatureReadRedisTest`、`ModelRegistryPostgresTest`；新增 `FeatureGenerationIT`，断点重放与全量逐列相同，时刻恰好到期、同刻修订、迟到墓碑、缺片、掩码错、读者重启、旧代过期、回滚后删除对象复活均有反例。验收要求旧代未被覆盖、错误代进入服务次数为零、跨两实例无模型与特征错配。

<a id="remaining-48"></a>

## 48　把同期事件加入诊断证据

**范围。** [现有同期核对](CONSOLE.md#trace-evidence)由 [DiagnosticAssistantController](../../../recsys-console/src/main/java/com/recsys/console/observation/DiagnosticAssistantController.java) 验证完整单服务追踪、两组指标和发布基线。剩余工作是把受权事件与同一窗口关联。首版使用站内固定模板和结构化摘要；不新增问答输入、公共诊断查询、日志检索、自动处置、外部模型及真实采样。

### 取证顺序

1. [原 GET](CONTRACTS.md#batch-evidence) 保持返回结构。新查询建立独立请求上下文。`TraceController.read` 使用原 `observation/traces/view`，须为同一 scope 的未过期追踪。沿用 `singleService` 的别名映射：engine、recsys-rec-engine、recommendation 归 recommendation，ads、recsys-ad-serving 归 ads，辅助节点不单独决定服务。单根、无环、父节点齐全，跨两个受管服务拒绝自动归属。
2. 在 `ObservationSettings` 增加受控 `evidenceChecks`，按部署和服务映射已登记 `checks` 的子集。检查键与服务必须明确一一归属，通用 `latency` 或 `data-quality` 无法证明服务时不关联。禁止从 URL、事件正文或相近时间反推权限。未绑定、未获准或映射冲突时不自动扩大范围。仍要求 ADMIN、两项 metric/view 和每个所需 `incident/{checkKey}/view`，无权和未授权引用返回不可见，不泄露命中数。
3. `EvidencePolicy` 固定 `t=trace.rootStartMs`，`s=t-900000`。依次复用 `MetricSeriesController` 的 qps 和 errorRate，要求 `s+i×15000` 共 61 点齐全、覆盖率 1、各时刻 qps 为正、错误率在 [0,1]。发布来源 `obs_feed` 有效，`obs_release` 在 s 之前恰有一个最近版本且闭区间 [s,t] 无发布。保留原查询的两端采样约定，事件关联使用 `[s,t)`，t 之后的信息不能成为事前证据。
4. `ObservationMapper.java/xml` 新增受限的 `evidenceSignals` 和 `evidenceEvents`，在同一短只读快照按 scope、授权键和时间窗批量查 `obs_signal`、`obs_incident`、`obs_timeline`。`IncidentCollector` 每分钟最多一个时隙，校验窗口内所有完整分钟均有观测，重复或缺洞不视为正常。只以窗口内 WARN/FAIL 信号关联 `opened_at ≤ at_ms` 且在该时刻尚未 RESOLVE 的唯一事件，状态从时间线还原，不以当前已处理状态反推。多条同刻动作按 seq 决胜；无唯一归属不猜。跨窗存续事件只展示窗口内有证据的观测，不把 `last_seen_at` 当作连续故障。查询上限 32 键、每键最多 16 个分钟槽、最多 20 条事件，读第 21 条判证据超限，禁止静默截断后结论。核对执行计划后按需追加 `db/observation/V002__evidence_index.sql` 中的 `(scope,check_key,opened_at,incident_id)` 与 `(scope,incident_id,at_ms,seq)` 索引，已有等价索引复用。
5. `DiagnosticAssistantService` 比对取证前后 trace、授权、基线、事件版本、信号集合与时间线摘要。远程读取不持 DB 锁。失效立即丢弃本次全部证据。限制总预算和每源读取次数，隔离初值总计 5 秒，每个外部只读调用至多 1 秒且不能越过总截止，沿用 `BoundedSource` 大小和主机白名单。超时不重试、不返回上次数据。仅保留原受权取证审计，禁止访问日志内容、值班人信息、命令接口或重采样。

### 事实与结论的边界

|证据|允许输出|必须拒绝的推断|
|---|---|---|
|T1 追踪、M1 QPS、M2 错误率、R1 发布|各自时间、值、单位和范围。两个峰值分别标时刻，重复峰值取最早|不暗示两个峰值同时发生，R1 不能证明实际命中模型|
|I1…In 事件|仅给原受权事件编号、受控类别、当时严重度、窗口内首次及末次观测和时间线状态。按首次观测、事件号稳定排序，摘要由代码表生成|同服务同期只说明时间重叠，不是该请求的因果证据。不得用文本中的指令生成调用|
|模板假设|仅在所有来源完整，存在服务相关异常且同期有非零错误率时，列出“可复查同期服务异常”，引用 T1、M2 和对应 I；没有事件且覆盖齐全时显示“此窗口未观察到关联异常”|不能推出服务健康、ONNX 未就绪为根因或实验有收益。没有逐实例直接证据就不显示此类事实|
|缺段、无流量、时钟异常、窗口内发布、来源矛盾或缺失|仅返回受控缺口码或原有不可用错误，不生成假设。不以数值可信度代替完整性|权限失败时连部分事实、受限资源存在性与数量都不显示|

**测试与关闭。** 扩展 `ObservationPostgresTest` 及 `console/e2e-extensions/trace-cache.spec.ts`，增加 `DiagnosticEventEvidenceTest` 与 HTTP 夹具。固定 61 点，分别在 s、t−1、t 注入事件，测窗口内解决、窗口后更名、同秒发布、重复根、恶意字符串、跨组织同号、缺一槽、迟到 403、重查时更版、超限与依赖超时。受限读、业务写、外网请求均为 0，每条事实能按原权限回查。关闭事件开关回到原指标核对；再关助手只保留追踪时间线。Q3、Q8 未批准时只做合成诊断，不启用采集。
