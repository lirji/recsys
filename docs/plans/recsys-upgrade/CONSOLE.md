# 控制台和本人页面详细设计

[实施方案](PLAN.md) · [接口契约](CONTRACTS.md) · [验证手册](VERIFICATION.md) · [设计规范](../../../DESIGN.md)

## 1　入口与权限

保留 [现有路由](../../../console/src/router.tsx) 和导航。沿用 ADMIN、ADVERTISER、USER，算法、运维、经办和复核是工作职责，具体动作由服务端核准。下表带“新增”的路径是设计假设。旧调试入口原有角色与数据访问要同时检查，新增受限调试仅向 ADMIN 加调试权限开放。本人页不显示可编辑 userId，广告主只访问授权对象。

|编号|入口与路径|第一屏的判断与动作|返回及降级|
|---|---|---|---|
|01～09、32～33|`/overview → /diagnosis → /ops`，新增 `/ops/runs/:runId`|先看范围、预期与实际版本、成功时间和影响。区分容器 UP、模型就绪、已命中、数据为空或过期。选任务查看输入摘要，预检后才可触发|回原状态筛选与任务行。失败显示失败步骤、已提交区间、可续办点。不能把未验证显示为通过|
|07～08、24～31|`/recommend、/recall-lab、/strategy-lab、/feed、/search-ads`|固定用户、场景和批次。对比先展示两侧执行路径和回退，再展示条目和漏斗。广告试算显示报价和无计费标识|编辑条件后保留“上次运行”快照，重新提交才生成新批次。历史禁写，失权清空。旧接口不代替纯计算|
|10～12、20、23、26、37|`/reports/ab-report → /bucket-board → /experiment`|先看文件版本、数据来源、场景、用户数、窗口、水位和可比较性。原始与 CUPED 分列。缺口逐项定位，生效版本与实际执行分别展示|回原文件和桶。历史不能直接改权重；打开当前版本再对照、确认。冲突保留差异并重新读取|
|13～16、19、21～22、48|`/alerts → /diagnosis → /observability`，恢复摘要放在 `/ops`|告警信号和正式事件分栏。按授权记录、固定时窗查看调用树、目标、日志和处置记录。恢复按来源列下一位点、最老待办和差额。助手在诊断详情打开|保留来源筛选与选中行。未采样、缺段和无数据不表示健康。助手不可用仍能看已有证据。浏览器无直接恢复权限|
|15、30、34～37|新增 `/me/feed → /me/preferences`|30b 先开只含自然内容与受权回执的试点页。34 后内容卡片按标题、理由、反馈排列。明确单条降权、减少类目和硬屏蔽，屏蔽确认影响范围。偏好页显示目标、状态和期限|撤销使用已提交的规则版本。回列表定位下一合规项，全部屏蔽时给偏好入口。切身份重建会话|
|38～41|保留 `/query → /search` 诊断，新增 `/me/search`|文本、建议、图片预览和提交分步。展示原词、改写、结果和可恢复条件。无命中展示纠错或清空筛选，备用内容单独标记|返回保留同一身份内非敏感筛选与滚动位置。清除图片立即释放预览，上传失败可改用文本。原始词、图片引用不进入持久历史|
|17、18、42|`/advertiser/:id` 下新增 `campaigns → campaigns/:campaignId → groups/:groupId`，继续到 `/advertiser/ad/:adId`|先显示广告主、计划和组的生效状态、继承限制、预算日，再看广告和创意。未分组单列，父级停投说明原因|保留原广告直达、审核筛选与游标链。授权范围改变重置选择。保存后区分目录完成、投影传播和实际生效|
|43～45|上述广告主详情下新增 `simulation、conversions、finance`|分别显示模拟区间与依据、脱敏转化三阶段、资金余额与冻结/待核对/差异。沙箱资金与正式账单分区。模拟不提供直接投放按钮|按原运行号、事件号或命令号恢复。无权限时不请求详情。真实回传须服务器身份，页面无代提交入口|
|46～47|新增 `/models、/features` 与各自 `/:id/versions/:version`，关联 `/experiment`|版本列表 → 依赖与消费者 → 测试证据 → 预发布检查 → 审批与回执。先显示目标实例和实际覆盖，历史版本只读|返回保留按版本筛选。部分实例未就绪不放大流量，回滚通过新命令提交并跟踪|

## 2　组件树与文件级变更

以下路径相对 [console/src](../../../console/src)，`+` 表示新文件或拟新增组件。复用现有布局、表格、图表、回执及状态控制，不增加第二份登录态或 QueryClient。

```text
main.tsx / AuthProvider / GlobalUserProvider / BrowserRouter
└─ App.tsx → RequireAuth → AppLayout(key=epoch) → router.tsx / lazyPage
   ├─ pages/project/ProjectOverview → Diagnosis → +ReadinessPanel
   │  ├─ +ServingStatus → +InstanceVersions → +QualityReasons
   │  └─ +AssistantPanel → +EvidenceLinks
   ├─ pages/project/OpsConsole → +JobRuns → +RunDetail → CommandReceipt
   │  └─ +RecoverySummary → +SourceWatermarks
   ├─ pages/project/Alerts / Observability
   │  └─ IncidentList → IncidentDetail / IncidentLogs → ServiceHistory / TraceTimeline / Experience
   ├─ pages/online/RecommendConsole / RecallLab / StrategyLab / FeedConsole / SearchAdsConsole
   │  └─ DebugSnapshot → +ServingEvidence → ResultDiff / ItemCard / HistoryDrawer
   ├─ pages/reports/ReportViewer → pages/experiment/BucketBoard → pages/online/ExperimentConsole
   │  └─ ReportBasis / ExperimentContext → +EligibilityPanel → CupedPanel / VersionEditor
   ├─ +pages/me/PersonalFeed → +ContentCard → +RecommendationReason / +FeedbackMenu
   │  ├─ +pages/me/Preferences → +RuleList → +PreferenceReceipt
   │  └─ +pages/me/PersonalSearch → +SearchSuggest / +ImageSearch → +ContentCard
   ├─ pages/adv/AdvertiserDetail → +CampaignList → +CampaignDetail → +GroupDetail
   │  ├─ AdList → AdDetail → CreativePanel / BidwordPanel / CatalogCommands
   │  └─ +Simulation / +Conversions / +Finance → +Statement / +Reconciliation / CommandReceipt
   └─ +pages/ml/Models / +pages/ml/Features
      └─ +VersionList → +VersionDetail → +CompatibilityCheck → +Rollout → CommandReceipt
```

|文件与目录|变更和状态归属|
|---|---|
|`router.tsx`、`api/nav.ts`、`api/access.ts`、`components/AppLayout.tsx`|同步路由、导航、图标、命令面板、深链权限与懒加载。新增本人单独分组，不触发 showsDebugContext。详情只从父资源进入。experienceTemplate 改为审批白名单，敏感新页面不自动成为采集模板|
|`config/features.ts`、`vite-env.d.ts`、[编排](../../../docker/docker-compose.yml)、`scripts/check-runtime-config.py`|沿用 VITE_CONSOLE_FEATURES 构建键。提议分域 readiness、debug-decisions、job-runs、me-feed、me-search、image-query、campaigns、simulations、conversion-read、finance、models、features、assistant。各有写入的域另设 commands，写依赖可查。本人 session-send 和体验发送分别授权。检查构建输入、后端真实开关和能力返回|
|`api/client.ts`、`api/scoped.ts`、`api/contract.ts`、`api/queryKeys.ts`、`hooks/useScopedIdentity.ts`|管理读沿用 scopedGet。本人新增 `hooks/usePersonalIdentity.ts`，不扩展可编辑调试身份。key 含身份代、范围、资源、版本、筛选、游标与批次。先校验响应再投影。停权清缓存，取消传 AbortSignal|
|`api/recommend.ts`、`api/feed.ts`、`hooks/useDebugParams.ts`、新增 `api/decisions.ts`|输入草稿、已提交快照和实际运行证据分离。敏感输入不通过当前同步 URL 的逻辑，批次 key 不能代替命令号。旧 API 兼容展示只读结果|
|新增 `api/personal.ts`、`api/personalSearch.ts`、`hooks/useSessionSignals.ts`、`pages/me/`|本人数据、会话、建议和临时文件只在必要寿命内持有。复用 `exposure/receiptQueueCore.ts` 的有界队列模式，独立协议、身份、存储键和到期规则。不得复用沙箱回执|
|`api/advertiser.ts`、`components/adv/useCatalogOrigin.ts`、`useCatalogList.tsx`；新增 `api/campaigns.ts`、`simulation.ts`、`conversions.ts`、`finance.ts`|受限游标、精确文本 ID、广告主切换、原号回查。预算金额和流水以带单位十进制字符串显示。原 SandboxBillingReportPanel 只显示沙箱账|
|新增 `api/readiness.ts`、`jobs.ts`、`models.ts`、`features.ts`、`assistant.ts` 及对应页面|复用 `ScopedPanel`、`CursorButtons`、`CommandReceipt`。`api/versionCommands.ts` 继续管理实验与事件。按领域适配新回执，持久状态从服务端读取|
|`components/experiment/`、`components/observability/`、`api/experience.ts`|在已有指标、历史和协作面板补授权范围、计量来源、实际命中与缺失状态，读写及采样独立启停。禁采页面不得发送请求正文和自由文本|

## 3　首屏布局与状态转换

**策略对比。** 顶部固定本次输入和运行按钮，下方一行显示候选批次、是否可比和原因。两列各先列请求、实际、摘要和回退原因，再列分路贡献和前后位置。选中同一物品时同步高亮。窄屏按同一物品先 A 后 B，缺失位置用“未入选”。只有一侧成功可看该侧，差异与结论区禁用。禁止从诊断直接下发实验。

**广告与财务。** 顶部显示当前广告主、来源、币种、日期和最后核对时间。中部按可用、冻结、已入账、待核对拆分，报价另列。表格提供原交易与关联凭证抽屉；确认页同时显示账户、原单、金额、影响、版本和批准主体，改变任一字段取消原确认。回执区不随刷新或切换筛选丢失服务端状态。渠道成功、账本入账、投影完成分别有时间点。

**本人搜索。** 首屏一个查询区，联想列表支持上下键、Esc 与显式提交。中文组合输入过程中不发请求、不触发 Enter 提交，结束后防抖；较早请求即使晚到也不得替换新批。图片选取 → 本地预览 → 确认上传 → 查询 → 主动移除或到期。关闭弹层撤销预览 URL，服务端删除未完成时按原号查询，不把页面关闭说成服务端已清除。

|状态|显示及允许操作|禁止的误判|
|---|---|---|
|未启用、未授权、未绑定|隐藏未启用入口；深链给出权限或绑定状态，撤销受限请求|入口隐藏不能替代服务端鉴权|
|初次载入、刷新失败|骨架和可取消加载。同范围可保留最近成功快照及时间，旧数据不能触发需新版本的动作|切换主体或资源后不得沿用旧值|
|无数据、真实零、过期、部分缺失|分别给无样本、数值 0、过期时间和缺失项。图表缺点断开，表格可核对|缺失金额、模型、统计和 SLA 不填零|
|编辑、校验、确认、提交|焦点到首个错误。确认时锁定意图，提交期间同对象防重。变更对象立即失效|重复点击不能生成新意图|
|已受理、处理中、暂停|显示原号、已完成步骤、下一次查询和恢复入口；有界轮询，到限改手动|受理不代表完成，不伪造百分比|
|网络中断、超时、响应不合法|标“结果待核对”，先查原号；404 仍保留未知。重新登录后由服务端恢复有权待办|禁止自动再扣、再发或切旧写补做|
|版本冲突、业务拒绝、成功|冲突重取版本并展示草稿差异，拒绝说明可修条件，成功重读权威和传播进度|读到旧版本不允许覆盖新状态|
|身份代变化、撤权、停收|取消请求/轮询，丢弃晚到响应，清列表、图表、草稿、上传和未发信号。停收保留合法查询与清理|不能把上一身份未决命令交给下一身份|

## 4　跨页恢复和视觉验收

列表进入详情保存合法筛选、游标链、来源资源与原行。返回按权限和版本复核，游标失效回首批，末行删除回上一有效批，无法恢复时说明原因。只保存已准许的稳定引用，真实查询词、主体映射、图片、凭证、订单和 AI 文本不写 URL、日志、体验采样或跨身份缓存。

按 [DESIGN.md](../../../DESIGN.md)、[tokens.ts](../../../console/src/theme/tokens.ts) 和 [antdTheme.ts](../../../console/src/theme/antdTheme.ts) 复用浅色主题。992 以下侧栏变抽屉，768 以下条件、结果、动作依次纵排。局部表格允许滚动，长 ID 可换行。状态有文字，图表有等价表，按钮可键盘操作，进度使用适当的 aria-live，弹层关闭回原触发器，尊重减少动效设置。

实施时每轮执行令牌检查，在 390、767、768、991、992、1440 宽度渲染并截图，覆盖长标题、长 ID、金额、小数、跨页返回、组合输入、切账号、空集、过期和失败重试。检查遮挡、焦点、点击命中、请求次数和真实写入结果，修改后复测。设计文档本身没有修改任何页面或令牌。

<a id="jobs-ui"></a>

## 作业与模型证据页面 · 2026-12-30

**开关和入口。** 构建时按需在 VITE_CONSOLE_FEATURES 增加 readiness、job-runs，操作另加 job-commands。入口只面向管理员，服务端另按 [作业与授权](QUALITY.md#jobs-audit) 和 [模型准入](SERVING.md#rank-admission) 校验。关闭写入口保留回查。关闭 job-runs 后恢复原热配置和旧作业状态，深链不发敏感请求。

**核对流程。** /diagnosis 同时显示模型部署清单与当前实例的请求窗口。清单外实例、重复启动或实际版本不符均不能判为全部就绪。缺窗口和零流量分别显示。/ops 选中状态与批次后进入 /ops/runs/:runId，对照运行、检查点、租约、尝试、质量分子分母及当前策略门槛。返回时按原历史条目还原筛选、游标与焦点。游标过期重新读首批。页面显示读取时间，刷新重新核验。

**命令。** 在已登记计划核对输入摘要，预检成功且本人具有运行权限才可申请执行。续办和取消显示原运行号和版本，单独确认。202 后最多主动查询四次，回执不明时仅允许原号查询。取消与执行独立编号。重进页面可在“我的回执”查询。身份变化清空临时历史。隔离前端测试使用脱敏构造响应，服务端用实际数据库和权限组件另测。

**复验。** console 目录执行 npm run lint、npm run test:run、npm run build、npm run test:e2e、npm run test:e2e:extensions。四个新增场景在 Chromium、Firefox、WebKit 和六个宽度通过，覆盖失联、拒绝、质量过期、恢复焦点和原号查询。两个策略对比场景用 VITE_DEBUG_DECISIONS_ENABLED=true 独立构建后按文件补跑。

<a id="personal-ui"></a>

## 本人推荐与偏好 · 2026-12-30

`VITE_AUTH_MODE=oidc` 和 `VITE_CONSOLE_FEATURES=personal` 同时开启后，在个人空间进入 `/me/feed` 和 `/me/preferences`。登录配置沿用 `VITE_CASDOOR_ISSUER`、`VITE_CASDOOR_CLIENT_ID`、`VITE_CASDOOR_ORGANIZATION`。仍由网关和服务端签发许可，旧版演示身份无入口。未批准的内容没有交付，删除、屏蔽或权限撤销后回查也不能恢复原内容。新路由排除在页面体验采集之外。

- 获取推荐须主动操作。仅在本文档有焦点、前台且卡片连续达到服务端指定比例和时长时发送可见回执。详情点击与原曝光绑定。重复点击不新建事实，离线暂存有界，原号回查确认后再处理未知写入。回执队列仅驻留内存，离开页面或切换身份会取消，不能依此保证关页后的最终送达。
- 仅展示允许公开的理由文本。调整推荐前二次确认，偏好以版本写入，冲突刷新。回到已保存的批次时仍查服务端。浏览器只持有个人操作号、身份范围摘要与期限，个人操作日志不存搜索词、内容或授权引用。
- `personal-sessions` 还要求身份服务签发可核对的会话标识、后端单独许可和用户主动开启。退出时限时关闭，无法确认时依赖服务端到期。没有可验证设备标识时不显示会话开关。
- 回归执行 `npm run test:e2e:personal -- --workers=2`。该套件使用独立构建、受控 OIDC 会话和隔离响应，覆盖屏蔽、撤销、断网、切换前后台、达标计时和会话清除。另见真实授权码联调。默认关闭新入口和下游写入即可停止试点，保留已受理数据与发送义务。

<a id="personal-search-ui"></a>
## 本人搜索与合成样图 · 2026-12-30

**入口。** 在已有 OIDC 个人入口的构建开关中追加 `personal-search` 后可进入 `/me/search`。联想和样图分别再开 `personal-suggestions`、`personal-images`。登录、绑定、检索开关、内容授权和回执仍由服务端核对。入口关闭时无查询和样图预取。关闭子功能可单独退回文字检索。

**操作。** 输入法确认前不查询。候选按方向键和回车填入，再次确认才搜索。支持 Escape、恢复原词、无结果纠错、拒绝联想后继续文字检索。建议与纠错都不产生交付。过时响应不得替换当前词。离开结果进入偏好，浏览器返回时只在原身份与历史条目按原操作号向服务端重读，重读后恢复滚动位置。只在当前页面内存暂存查询，关键词、样图和临时图片引用不进入 URL、日志或浏览器持久化。交付项复用推荐页的资格计时、反馈和撤权处理。

**样图。** 只允许服务端清单列出的合成图。点选可预览，取消不发上传请求，明确确认才发送原始图片字节。浏览器撤销本地预览，移除向服务端发送删除指令，响应丢失显示待核对并读回状态。图文可组合，真实图片不开放。服务端适用 [图片试验的限额与过期约束](PRODUCT.md#image-lab)。

**复验。** `npm run test:e2e:personal` 对输入法、候选选择、原词恢复、偏好返回、慢响应、纠错确认、图片选择、上传和删除回查做交互检查。跨浏览器指定 `CONSOLE_CROSS_BROWSER=1`。真实登录另由 [授权码联调](INTEGRATION.md#authorized-browser) 负责。

## 42～45 实施细化与决策记录

沿用已批准的第 1～4 节。目标为广告主和管理员在隔离域核对投放配置、模拟结果、回传阶段、资金和审批。禁止浏览器代交渠道结果、自动重发、真实付款和开通共享环境。比较单一大页与按既有子路由延迟挂载，选后者，避免进入一个域就查询其他域。组详情在客户端遍历全部游标会读取无关记录，选用服务端已有父级加资源查询，错配返回查无记录。仅假设使用原有隔离身份与策略，未提供的渠道明细时间和真实迁移清单保持缺口。

1. 在 CampaignController 补 GET campaigns/{plan}/groups/{group}，沿用 CampaignService.page，核对父级、权限、版本。按 PilotHttp 使用字符串长整数、原号 PUT 与 GET、200 和 202，路径均在 /api/advertiser/{owner} 下。
2. console/src/config/features.ts 增加默认关闭的域开关及独立写开关。api/pilot.ts 复用 scopedGet、身份代和响应校验。router.tsx 与 pages/adv/AdvertiserDetail.tsx 挂载 ScopedPanel → operation-access → 受权入口或页头、原号回查和各域组件。未授权不挂载，403 或切换身份清数据。空、加载、错误可辨，确认锁定对象、版本与金额，未知先查原号，冲突重读，禁自动补发。
3. pages/adv/pilot 下按第 1 节路由拆分。Campaigns 核对 campaigns → 计划 → groups → 组 → ads → 广告，campaign-commands 附双命令头。Simulation 用 simulations/inputs、simulations 和 simulation-commands 冻结、取消及核对区间。Conversions 用 conversion-events 时间窗和管理号只读。Finance 用 finance/accounts、commands、entries、statements 分权核查，禁止自审，审批回查原申请。游标与焦点按来源恢复，缺少服务端事实不推算。
4. 在 playwright.extensions.config.ts 隔离开启，e2e-extensions 按六个断点测拒绝、错误归属、传播与有效、重复提交、超时与 404、原号恢复、无回传写、跨页返回、区间和金额。令牌、类型、单元、构建与对应后端验证分别登记。验收要求跨户详情和越权写为零、错误数据不能触发写、版本与阶段一致。若出现版本混用或错误回执立即关闭对应写开关，仍保留原号查询，关闭域入口可回退原页面。后续 46～48 继续按前述版本与证据契约执行。

<a id="pilot-ui"></a>

### 隔离操作页验收

构建时分别启用 `pilot-campaigns`、`pilot-simulation`、`pilot-conversions`、`pilot-finance`。提交另需对应的 `pilot-campaign-writes`、`pilot-simulation-writes` 或 `pilot-finance-writes` 以及服务端逐项授权。真实网关仅在 OIDC 模式允许受权管理。演示账号不能用来操作真实接口。撤权或切换身份后不展示前一账户数据。浏览器只按会话范围摘要保存最近命令号，未决先回查。

在 console 运行 `npm run test:e2e:extensions -- pilot.spec.ts`，设置 CONSOLE_SHOTS 可留存六宽度截图。隔离路由样例验证目录命令头、父级与传播混版拦截、冻结模拟、受限回放、转化三阶段与撤权、分权审批、响应丢失及 404 不补写。第一次自动化点击命中 AntD 的只读输入覆盖层，改为键盘展开后 7 项通过。与原扩展页共 37 项、单元测试 382 项通过。另在服务端用 CampaignPostgresTest、PilotAdminBoundaryTest、SimulationCatalogPostgresTest 验证 7 项。浏览器使用受控 HTTP 响应，真实网关到分片、渠道和账本的同批浏览器联调仍待验。页面仅展示已有接口提供的字段，未提供渠道执行时间、真实未分组广告迁移清单的部分不能从回执推断。

## 46～48 实施细化与决策记录

沿用上文已批准方案，面向管理员核对隔离版本和诊断证据。与让浏览器指定部署路径或指标模板相比，选部署方登记不可变输入、只读证据与成员，控制台按版本提交有回执的阶段命令。禁止直接上传、执行制品、切换生产实例及发送外部推理请求。未取得 Q1、Q3、Q5、Q8 时保留隔离验证。

1. 先在 recsys-console 增加 PostgreSQL 版本目录、证据和回执、Mapper XML 与资源授权。特征对照在离线侧按同一时点核验。部署方导入与控制台写分权，覆盖缺件、回退、跨版本、过期、重复、并发和回执重查。诊断复用 TraceController、MetricSeriesController 并按同一部署与固定窗口核验覆盖和版本来源，缺失、冲突或撤权不下结论。
2. console/src/api、config/features.ts、router.tsx、api/nav.ts 增加默认关闭的管理入口。/features、/models → /:id/versions/:version 复用 ScopedPanel → 列表、版本依赖、成员与证据、受权操作 → 回执。GET /api/console/{features|models}、同路径版本详情，命令按 UUID PUT 和 GET。确认绑定版本和前序状态，错误先回查，旧版不直接覆盖。AssistantPanel 在原追踪下按次请求受权证据，禁自由文本输入、禁自动动作。旧追踪保持可用。
3. 数据库测试、浏览器六宽度、令牌和现有回归分别验证。未获权请求不得读取受限数据，部分成员不得扩大流量，诊断证据必须标时窗和编号。关闭命令开关保留核对，关闭入口回退原路径，已注册版本和命令历史保留。诊断与版本管理相互独立。

<a id="trace-evidence"></a>

### 19、48 同期证据核对

服务端同时启用 recsys.console.observation 下的 traces、series、assistant，前端同时启用 traces、trace-assistant、series、trace-evidence 才显示核对入口。GET /api/console/traces/{traceId}/evidence 不接受查询参数。仅支持受管服务别名对应单一服务的完整树，使用根调用开始前十五分钟的 61 个采样点。两项指标均需授权，缺测、无流量、基线缺失或窗口内发布时均不返回事实。再次读取追踪和发布基线以核对授权与一致性。M1 和 M2 是各自峰值，R1 是窗口前最后一条发布记录，无法证明实际实例命中。隔离测试使用本机 HTTP 夹具、PostgreSQL 和 Redis，未连接共享采样源或外部模型。

<a id="batch-1-ui"></a>

## 第一批剩余设计 · 现有页面增量

[执行顺序](PLAN.md#batch-1) · [决策比较](DECISIONS.md#batch-1-choices) · [精确接口](CONTRACTS.md#batch-1-contracts)

### 目标与组件

只在现有页面解决四个判断：统计分母是否可信、两次计算能否比较、运行和目录命令是否真正生效、诊断能否回到有权证据。25、29、31、37 的训练、并发、缓存和校准不增独立菜单或后台控制权限。沿用 [设计规范](../../../DESIGN.md)、[令牌](../../../console/src/theme/tokens.ts)、Ant Design、懒加载路由、ScopedPanel 和现有 QueryClient。以下相对 `console/src`，加号表示拟增文件，其余修改已有组件。

```text
router.tsx + api/nav.ts + config/features.ts
├─ pages/experiment/BucketBoard、pages/reports/ReportViewer
│  └─ components/experiment/ReportBasis → ExperimentContext、+VisibleBasis
├─ pages/online/StrategyLab、RecallLab、RecommendConsole、SearchConsole、SearchAdsConsole、FeedConsole
│  └─ ScopedPanel → components/debug/+DecisionPanel
│     ├─ ServingEvidence、RecallEvidence、ResultDiff
│     └─ +DecisionHistory（只复用 HistoryDrawer 的展示，不复用旧命令）
├─ pages/project/OpsConsole → components/jobs/JobCenter → JobParts、CommandReceipt
│  └─ JobDetail → +OutputEvidence、Gate
├─ pages/ml/Registry → ScopedPanel → +ExecutionEvidence、原阶段确认与回执
└─ Observability → components/observability/TraceTimeline
   └─ AssistantPanel → TraceEvidence → +EventEvidence
```

### 路由、流程与状态

|入口及依赖|用户操作与可见内容|异常、清除与返回|
|---|---|---|
|26　`/bucket-board`、`/reports/ab-report?file=…`|`components/experiment/abReport.ts` 解析 [26](QUALITY.md#remaining-26) 的全批来源、成熟度、分母和点击计数，`VisibleBasis` 在原始/CUPED 切换旁独立展示。只走已授权 `ExperimentReportBinding.generateEvidence` 生成的 `ab-report-bound-*` 与当前文件上下文。未绑定的 `ab-evidence-*` 仍为离线诊断|既有报表角色不扩权，生效配置仍限 ADMIN。未成熟或分母空显示“暂不可计算”及原因，不能把空串转成 0。缺证据不渲染显著性、赢家及调整结论。改文件清除派生数据与旧筛选，不加入历史文件强制字段|
|27、28　`/strategy-lab`、`/recall-lab`|现有 `VITE_DEBUG_DECISIONS_ENABLED=true` 及 `recall-decision` 路径保留。隔离入口在路由、导航和组件同步限 ADMIN。新增 `decision-extensions` 时读取 [能力清单](CONTRACTS.md#batch-debug)，按同一获准组合选择模式、夹具和两侧策略或场景编号，再主动对比。按批次先列“请求 / 实际 / 原因”，再列差异|单侧不可用时仅保留另一侧，未对比、合法空、超时、回退分开显示。改变选择立即使旧结果失效。回看按批号重查，404 显示“历史已不可用”。不在 URL、localStorage 保存输入和结果|
|27　`/recommend`、`/search`、`/search-ads`、`/feed`|在专用隔离构建启用 decision-extensions 后切至 DecisionPanel，分别使用 NATURAL、NATURAL、ADS、FEED。选择合成夹具，展示限定的单次结果和模拟范围，不提供自然互动、广告操作、回传、实验或重发入口|禁挂载旧页面查询及 `NaturalActions/AdActions`，刷新、撤权、关闭开关、深链、打开历史、错误和浏览器后退均不能触发旧 GET 或行为写。原独立沙箱页面不改动|
|32、33　`/ops → /ops/runs/:runId`，`job-runs`，命令另需 `job-commands`|新增 `job-builds` 后选已获权管线、窗口和状态，页签分别显示命令、运行、质量。确认框按管线说明将读取的快照、影响、分区和续跑起点。详情显示 [输出](CONTRACTS.md#batch-jobs)、尝试、阈值、观察时间和过期时刻。`/diagnosis` 的 Readiness 只反映实例就绪|失联仅按原号回查。取消和续办各用新号并绑定原运行版本。质量过期、无数据、异常、未适用分开，时间到立即停用通过提示并重查。保留管线、非敏感筛选、游标链与返回焦点，过期回首批|
|47、46　`/features`、`/models` → `/:id/versions/:version`，`registry`|先查特征代、消费者和对照，再查模型成员。新增 `registry-runtime` 时在详情分列目录回执、执行阶段、实际绑定和每个成员命中。`registry-writes` 仍只允许原阶段命令，确认框列目标、前版、批准号、影响消费者和回切组合。受管目标冻结 executionId、proofSha 和 revision，提交前比对最新执行与目录，重做预演或修订变化使原确认作废。按契约带执行关联头|部分成员缺失、执行未知、审批失效、确认过程中版本变化时禁晋级。AWAITING_RECORD 只可确认匹配的下一阶段，不能以未切换为由阻止必需的阶段确认。ACTIVE 目录回执不显示“部署完成”。未配置执行器时明确“仅目录核对”|
|48　`/observability` 请求详情 → TraceTimeline → AssistantPanel|保留原单次诊断和同期指标入口。另需 `traces,trace-assistant,series,trace-evidence,incidents,trace-events`。主动核对[事件证据](CONTRACTS.md#batch-evidence)，显示事实、窗口、编号、待验证假设和缺口。受权事件从原 `/alerts` 详情机制回查|缺一引用不出结论，撤权清空证据和关联入口，关闭抽屉取消请求。未观察到事件和采样不完整分别显示。禁自动拉日志、提交事件动作、生成自由链接或发送推理请求|

### 开发顺序和验收

1. 先给 `api/contract.ts` 的既有校验函数补调用用例；新增 `api/decisions.ts`，修改 `api/jobs.ts`、`api/registry.ts`、`api/traces.ts`，覆盖新增 DTO、字段类型、次序、范围、未知枚举和跨版本响应。`ServingEvidence` 当前直接 POST，统一迁入诊断适配器。维持 `api/registry.ts` 的 200 与 revision 加一检查，不能按通用 202 解析。`api/jobs.ts` 的 plan、validateJobIntent、`api/versionCommands.ts` 及 `components/jobs/jobPresentation.ts` 同步白名单，移除固定“发布巡检”说明。新增构建开关由 `VITE_CONSOLE_FEATURES` 逐项打开，`decision-extensions` 本身强制六页隔离，不依赖其他开关组合来避免误发。
2. `ScopedPanel` 传身份快照；查询键包含身份、业务域、管线或模式、资源版本、批次/执行号。诊断与证据使用 `enabled:false, retry:false, gcTime:0`，仅显式操作请求，禁止自动刷新或在窗口重新聚焦时回放。每次开始先撤销旧 AbortSignal、清空旧展示，新响应须匹配身份 epoch 和提交序号。换号、切组织、退出或撤权时清空缓存、抽屉、选择与草稿。401/403/404 按来源分别清理敏感数据，已提交命令 404 仍保留同身份下的待核对编号。
3. 先做只读页及角色过滤，再接旧命令确认与 `useVersionReceipt`。状态为“待确认 → 提交中 → 已受理或已完成”，不明时只允许核对。409 重新读版本后另行确认，停写仍可查旧号。对照执行记录的原修订和登记后修订，特征登记不显示组合切换，只有模型已验证且绑定纪元相符才显示实际命中。目录原回执沿用 `api/registry.ts`，不复用不兼容的作业状态机。执行查询与目录分离，禁页面发执行器指令。关闭新能力依次停新提交、核对在途、撤展示；隔离构建先保留原只读 POST 或显示停用，绝不在运行时切回旧业务请求。
4. 在 `console/e2e-extensions` 的 `fixture.ts` 默认拒绝未声明请求。扩展 `experiment.spec.ts`、`recall.spec.ts`、`jobs.spec.ts`、`registry.spec.ts`、`trace-cache.spec.ts`、`observability.spec.ts` 和新 `decision-isolation.spec.ts`。分别构建原版、已有隔离模式和本批扩展，校验无权深链、重复提交、回退、跨身份迟到、过期和停用。浏览器拦截计数、实际网关授权、后端真实数据副作用分别留证。
5. 实施时每一轮 UI 变更按 `frontend-design` 运行令牌、渲染截图及修正复验。390 下单列显示完整原因，767/768 和 991/992 检查断点，1440 核对双侧表格。长 ID 可换行、跨侧列头可辨、状态不只靠颜色、键盘可聚焦、弹窗结束焦点回原控件、页面无横向溢出。保留构建与性能预算，新增大面板延迟加载。验收见[分组清单](VERIFICATION.md#batch-1-checks)。
