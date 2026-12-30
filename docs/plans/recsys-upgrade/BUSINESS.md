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
