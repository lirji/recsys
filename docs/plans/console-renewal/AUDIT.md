# 搜推广控制台 · 前端体检与产品机会

基线 93deaf9c，2026-12-29。读者为推荐工程师、广告运营、实验负责人和平台值班人员。配套 [详细设计和唯一实施计划](PLAN.md)。本文件的行号均指基线，前端路径相对 console/src。

## 证据范围

- 路由源 router.tsx:67–95、App.tsx:29–45、api/nav.ts:37–73。5 组、17 个菜单目的地、22 个业务路由模式。按守卫静态统计 USER 9、ADVERTISER 16、ADMIN 22。另有登录、回调、根路径和未命中重定向。角色可进页不等于可操作某个对象。
- 独立 worktree、npm ci、Vite production、默认 legacy 构建，Chromium 151。Playwright 在浏览器边界拦截全部 API，业务数据为 DTO 样例。登录 1 页与 ADMIN 的 22 页各测 1440×900、768×900、390×844，共 69 次布局测量，桌面和手机各 23 张截图。动态页取广告主 1、广告 7、ab-report。宽度按同页从宽到窄变更，不能代替窄屏直入、真机、读屏或全状态测试。回调、真实 IAM、生产指标、真实写入及开关组合不计入 69 次。
- 证据标记「复现」为隔离浏览器观察，「契约」为读写两端核对，「静态」为源码路径或风险，「提案」为自主设计。下列优先级按误操作、对象隔离、错误结论、任务中断、阅读成本排序。P0 首先防止错误提交与跨身份残留，P1 恢复主流程与可信决策，P2 提升效率与长期维护。
- 原有优势值得保留。路由 lazy、Query 缓存、菜单与命令面板共享定义、统一错误目录、曝光队列的主体和代次、广告主精确字符串 ID 和有效权限、真实 A/B 报表、数据质量逐项判定、减少动效、跳至主内容。console/src 199 个文件，已有 39 个单测文件、8 个默认和 5 个专项浏览器测试文件。无 DESIGN.md 或项目令牌检查，theme/tokens.ts 和 antdTheme.ts 已有品牌、领域色、圆角与组件基线。

## 逐页检查与改进清单

|编号 / 级别 / 证据|对象、复现或定位|用户影响与复验目标|
|---|---|---|
|01 P0 复现|online/SearchAdsConsole:117–169，用户 1 的 req-001 出结果后改顶栏为 2，未重查点转化，拦截到 requestId=req-001 与 userId=2|旧交付错误归因。锁定已下发对象，草稿变化先重查或复原，绝不混用。AdPipeline.java:236–238,282–300 表明检索也可能产生计费影响|
|02 P0 复现+契约|同页 outcome 回复 false 仍提示已回传，每次点击重建事件号，三个入口都缺少在途锁。GrpcAdServingGateway.java:303–313|重复与首次写入无法区分。重复、未知和已接收分开，核对同一意图最多一次在途，禁止自动重放|
|03 P0 契约|api/types.ts:62–86、api/ads.ts、SponsoredAd.java:27–42 的 long，Number 不能区分 9007199254740992 与相邻 ID|列表、回传可能指向错误对象。优先精确文本，无可靠值时阻止相关动作。旧响应仅安全整数可用|
|04 P0 复现+契约|advertiser/ad/7 → 新增创意预填 approved，CreativePanel:33–37,184–190，CreativeUpsert.java:10 仅 active/paused|默认新建违反约束。启停与审核分开，未知状态显式重选，测 POST、PUT 实际值|
|05 P0 静态|hooks/useAuth:77–98,152–178，client:46–70，queryKeys:10–16。切换先清凭据，仅失效查询；登录失败仍有旧 user。迟到 401 会清新身份|旧列表、历史、草稿残留及意外退出风险。跨标签、同主体续期、角色变化、失败切换分别测，保留服务端权限判定|
|06 P1 复现|/recommend 初次成功后点获取推荐，累计仍仅 1 个 GET。相同 setApplied 模式还见 /search、/search-ads、/feed、/query、/recall-lab、/strategy-lab|重试、历史和对比不可信。显式运行发新请求，A/B 同一批，重连不自动制造曝光|
|07 P1 静态|useUrlParams:7–30 数字宽松，useRequestHistory:20–41 第 21 条淘汰未清选择；历史按 dataUpdatedAt 推送|链接可含越界条数，旧缓存被当成新结果，虚选可触发对比。限制范围，保留真实存在的两个条目|
|08 P1 复现|/user360 主数据先到、物料迟 120ms，近期行为仍显示 #1。User360:55–85 的列闭包遗漏 lookup，查询后链接和全局对象仍旧|物料晚到应补齐标题；重载和命令跳转指向已查用户，编辑未提交时保留结果标识|
|09 P1 静态|useItemMeta:5–19，推荐、搜索、混排、召回、策略、画像六处；ItemController 单批上限 200|加载、无匹配、故障均只见 ID。支持仅重取标题，保留排名与曝光链，201 个唯一 ID 分批|
|10 P1 静态|/recall-lab RecallLab:74,175–180 在筛选后重新编号；/strategy-lab:69–96 单改 B 复用 A|原第 8 名不应获第 1 名徽章，半失败不能比较；同次结果保留原始位次|
|11 P1 静态|/user-interests ColdStartInterests:39–56,78–90 与 User360:43 同接口不同缓存键，回读可能覆盖新输入|按用户隔离草稿与回执，明确当前对象，失败保留编辑，保存后回画像和推荐核验|
|12 P1 复现|/experiment 将首项 50 改为 42，切全局开关后回到 50。ExperimentConsole:49–100,120–177 即时写入旁却提示点保存|用户误以为开关是草稿，其他层工作丢失。隔离草稿，互斥写，逐项结果与回读。禁止假设整批原子或强制合计 100|
|13 P1 静态|/bucket-board:214–218,310–342,541–543，非显著 +80% 会混入显著 +2% 的胜出结论。旧五列报表 AbViz:23–28,55–90 行行标基线|共享显著性判断，单桶、零分母、基线重复、CI 缺失均降级，聚合无观测不能画 0|
|14 P1 复现|/reports/ab-report?file=ab-report-20261017.csv 索引 503 时同时显示错链、服务失败和分类无文件。ReportViewer:59–71,83–107,136–148|只在索引成功后判定文件。分类缺失、文件过期、读取失败分别给恢复入口，错链不请求文件|
|15 P1 静态|/reports 与 9 种分类。ReportsIndex:42–52 写死磁盘路径；ReportCompare:60–66,85–98,125–142 的 K 回退与控件不同，失败质量信号可进趋势|目录按可读范围说明。复用 inspectDataQuality，缺测断开，PSI 分窗口，不支持的类别不额外取文件|
|16 P1 契约|/advertiser、/:id、/:advId/ads、/ad/:adId 的金额与状态。AdBillingFields:17–24、BidwordPanel:196–210、AdvertiserList:170–174，对照 CatalogBusinessPolicy:14–17,45–56,68–83|创建预算可空、出价为零、目标 CPA 缺失时会到服务端失败。联动校验并保留原精确 ID 和清除定向语义|
|17 P1 静态|两级广告列表及 /advertiser/:id/report → 详情。AdList:57–142、AdvertiserList:69–149、AdDetail:146–164|大集合定位成本高、删除缺对象确认、返回难找原行。按已加载集合筛选，保留筛选和定位，删除后回有效页|
|18 P1 静态|/overview ProjectOverview:54–61,166,229,270–292,384。目录链接未按角色过滤，刷新漏 metrics，RecFunnelHero:41–47 缺服务时一直检测中|全员总览不能引向受限页。刷新三资源，区分引擎状态与全站健康，突出异常服务和最近检查时间|
|19 P1 复现|/alerts 503 与绿色 0 同屏。Alerts:25–47、/diagnosis:53–74、/ops 彼此孤立|不可用不显示无告警。按稳定来源查新诊断，显示两次时刻；热配置只读，不能从告警推断工单或直接变更|
|20 P1 复现|AppLayout:398–527，390 宽下 8 个在线页文档和身份右边界均为 559，另 15 页为 390。推荐结果理由一字一行，操作被裁|导航抽屉、上下文换行与按页呈现，结果行分层。除专用表格等局部区域外不允许整页横滚，身份控件可见可点|
|21 P2 静态|PageHeader:28–30 用 div，说明色 #8a94a6 对白约 3.06:1。CollapsibleCard 未报告展开，FunnelBand 隐藏整条有意义指标|语义标题、次文字对比、键盘折叠、阶段可读、保留减少动效。主题与视觉验收进入工程检查|
|22 P2 静态|CommandPalette:69–100 与 useCommandPalette:21–33，IME 回车可导航，编辑弹层内也能开全局搜索。/login、/callback 独立全屏|输入法确认不跳页，模态优先，退出恢复焦点。保留门户租户校验和回调顺序，不把调试记录带入认证页|
|23 P2 构建|Vite 生产构建 AntD 1105.40 kB / gzip 340.91，图表相关大块 1053.46 / 350.39。TracePanel 挂载即序列化，报告图表与重表格成本需分开测|保留路由懒加载，推迟 JSON 处理；大块大小不能证明首屏慢，不能把本地耗时称作线上 P99|
|24 P2 静态|.github/workflows/console-ci.yml 只有 lint、typecheck、单测、构建。ci.yml 另有特定 E2E；playwright.config.ts 重试 0 与首次重试 trace 不匹配|默认全拦截回归与专项隔离验证分开，避免泄露测试数据；不复用未知预览进程|

## 链路追踪与可观测性专项

|目前的可用证据|缺口与可推进方向|
|---|---|
|TraceIds.java:29–44 取当前 span，失败回退 8 位 UUID 片段。RecommendOrchestrator、SearchAdsOrchestrator 返回 traceId，FeedOrchestrator:112 用自然链路 ID。api/errors:112–130 已过滤错误 traceId|25 P1。成功面板只展示复制，失败页面常仅展示 message。提供有界、内存级请求记录，可按链路号、类别、结果筛选，关联响应和错误。32 位十六进制仅为候选，短号只能辅助本地定位。requestId 用于业务归因，不能当 traceId|
|docker/monitoring/tempo.yaml、grafana/provisioning/datasources/datasource.yml 设有 tempo 和 prometheus，已有 recsys-online 与 recsys-ads 看板。docker/docker-compose.yml 使用 legacy-obs，相关服务 TRACING_SAMPLE 默认 0.0|26 P1。配置存在并不证明运行或采样。可选管理员跳转 Grafana，未配置提供复制与排查说明。需实环境跨网关、编排、gRPC 验证才可证明父子 span 连通|
|SystemMetricsService:37–68 只返回四项当前聚合。默认推荐和广告 P99、推荐均值窗口 5 分钟，QPS 1 分钟，配置可覆盖。15 秒轮询。可用、无值、未接入、读取失败有不同含义|27 P1。当前页看最近观测变化、时间与断点，独立于浏览器单次耗时。按服务、时窗、百分位和错误率查询历史需要新的受控服务端契约|
|AlertsService:21–47 按检查结果投影三类只读信号。没有告警 ID、事件历史、处理人，也没有 span 查询 API|28 提案。可立即建立来源到诊断与报表的入口。内部瀑布图、日志检索、SLO、告警认领需要授权、留存与新增契约，见计划后半部分|

已检查历史抽屉、两条对比、调试 JSON、命令面板、身份菜单、表单编辑、驳回、创意、竞价词、删除确认、开关清空和报表比较的源码入口。仅上述标注复现的交互进行了基线反例验证。切换自然/混排/广告 Sandbox、大额计费、OIDC 外部登录、真实 Tempo 和数据库不在该批实测范围。

## 第二次巡查 · 12cd4f01

2026-12-29。第一轮基线 93deaf9c 的 01–28 在上文。沿用同一组页面和实际服务代码，新增证据与用户操作如下。编号在 [实施计划](PLAN.md) 的第二阶段复用。屏幕宽度为 CSS 像素，所有对抗性响应由本机 Playwright 拦截，未向业务系统写入。

|编号与影响|现场、入口及证据|改进与通过条件|
|---|---|---|
|29 P0 错用户写入与重复回传|RecommendConsole:107–118、SearchConsole:95–106、api/behavior:4。请求用户 1，响应用户 2，同步连点两次，两页均发出 2 条 userId=2 的 POST，返回 ok=false 仍提示两次成功。BehaviorController:35–40、BehaviorService:83–98、BehaviorMapper.xml:4–17 证实重复点击也可能 200，自动曝光后再上报会额外写入|精确核对用户、场景、物料和曝光；交付内互斥；额外曝光确认；回执仅说明接收与否；不自动补发|
|30 P0 错对象与不确定写入|api/user:9–16、user360:5–8、ColdStartInterests:43–105。隔离 GET 返回其他用户的兴趣，页面显示了该类目。保存仅比 ok 和用户，回读失败也会丢草稿。client:59–71 对写请求也尝试续期重发|读写核对提交值与归属，清空确认，回执与回读分开。续期成功不重放普通写，禁止旧身份回填|
|31 P1 多级返回失焦|components/adv/useCatalogList:19,54–80 只有一条全局记录，下一级覆盖上一级。AdvertiserReport:80 直达广告后缺少返回报表路径。筛选 replace 会丢来源 state|按历史条目限量保留焦点和页，保留 URL，重复名称和删除末行均能返回有效位置|
|32 P1 窄屏与键盘|390 截图中 SearchAdsConsole:134–205、AdvertiserList:92–130、AdList:59–120 的价格、报表、审核或回传位于水平滚动区外。StrategyLab:170、BucketBoard:283、ReportViewer:147 缺控件名称，AdvertiserDetail:118 链接套按钮|窄屏聚合单行对象，原字段和排序可达，动作只挂一次，单一焦点，窄屏长 ID 可断行|
|33 P0 证据误配|TracePanel:47、DebugSnapshot:10 按 traceId 找最新项。api/observations:32 的计数器刷新重置，而历史状态仍保留旧号。搜索广告 DTO 被复制。同 trace 多次请求、短 ID、缺 ID 及刷新都可能错配|响应对象精确关联，跨文档编号隔离，淘汰和清空提示失效，不按相似记录补位|
|34 P1 诊断时序与样本|Diagnosis:24 继承 5 秒缓存，告警后可能直接读到旧检查。Observability:81 仅和首项去重，T1、T3、T2、T1 会碰撞；失败无采样缺口|有效来源和筛选，强制新读，时间分开。缺测、不可用、失败和 0 各有含义|
|35 P1 浏览器体验与权限|ErrorBoundary:37 会写原始异常和组件栈。exposure/identity:32–52 的身份不含 OIDC owner。现有观测只有 GET 摘要，缺少页面、前端异常和交互指标|按身份、路由模板和文档起点采集。停用零发送，禁发原文。身份或组织变动清除本地样本|
|36 P1 目录可靠性与规模|CatalogWriteRouter:37–80、CatalogCommandController:8–24 有稳定命令头和回查，仅在可靠模式生效。AdvertiserMapper.xml:77,101 当前返回授权数组。现有 14 个前端目录写入口缺命令编号，删除后无法由原广告详情核对|开关与授权分离，可靠写先核实能力；命令进度与传播分开，独立游标。服务端列表另有查页契约|
|37 P1 实验误读|AbReportJob:109–124,267–304 的非 applied 也可有数字。AbStats:131–176 的覆盖率为曝光口径，调整均值可越过 0/1。AdReportJob:113–146 的 bucket 行只出现在原 CSV。ExperimentAdminController:50–131 无历史或版本|旧表继续读；调整结论独立、模型量不求和。版本与运行绑定，写入须核对当前配置|
|38 P1 冷构建可测瓶颈|严格配置同一 Node 20.19.6，独立无缓存 tsc 104.60 s。另一次 generateTrace 中 api/errors.ts 检查 102665 ms，httpErrorVariants[code]?.find 子表达式出现 9778 条计时事件，嵌套耗时不可相加。ESLint 另有 7 条混合导出警告|拆出纯类型明确的查找函数，保留全部生成码与严格开关，重测冷/热并消除警告|
|39 P1 脚本与图表故障|ReportViewer:13–21 静态引入全部可视化，ChartFrame:2、AdBiddingChart:1、echartsTheme:1 直接或间接整包导入。只有明细或请求失败也有图表依赖|按需注册和分类懒载，原表在可视化失败时可操作，用同样例同设备比较 JS、长任务和操作时刻|
|40 P1 能力缺口|GatewaySecurityConfig:76–86 当前允许公开读取 /api/console/**。指标仅当前值，AlertsService 只有信号快照，未发现敏感调用树、历史聚合、遥测或事件写接口。实验接口只支持即时快照和单项更新|不能以浏览器角色或开关代替资源授权。逐项列出 [缺口及联调条件](INTERFACES.md)，默认构建零拟议接口请求|
