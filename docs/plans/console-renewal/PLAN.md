# 控制台改进 · 详细设计与实施计划

基线与编号见 [前端体检](AUDIT.md)。按模块查看 [交付与验收](RESULT.md)，后续产品能力见 [扩展设计](EXTENSIONS.md)。用户授权在盘点和详细设计完成后实施，按 AGENTS.md 先完成五方向只读检查与独立方案评审，批准后才改产品代码。此计划为唯一执行顺序。默认中文、桌面为重度调试端，手机支持完整查看和安全操作。这是设计取舍，未进行用户访谈。

## 目标、边界与决策

工程师需要从一次异常推荐找出请求和可用证据；运营需要确认正在修改哪条记录；管理员需要区分信号缺失、系统故障与正常零值。验收以错误请求数、已提交的目标、首屏事实、原始数据口径和可恢复性为准。沿用 React 18、TS strict、Ant Design 5、React Router 6、TanStack Query 5、Axios、ECharts、npm lock，不新增基础设施，不开启采样、沙箱或资金开关，不接入外部遥测，不动生产部署。后端依赖仅设计，不能作为已交付能力。

|决策|方案甲|方案乙|采用理由|
|---|---|---|---|
|入口|另起一套独立监控系统|现有平台运维组增加管理员观测页，调试结果可跳转|选乙。沿用 RBAC、命令搜索和当前会话，不复制监控后端|
|同一异常的首屏|例，在线 2/3，推荐 P99 51 ms，广告 DOWN。先看漏斗和模块数字，异常在下方|先给异常服务、时间、诊断入口，再看各来源指标和请求，架构目录仍保留|选乙。漏斗描述业务阶段，无法证明哪个服务超时。总览保留引擎视觉，值班使用专页|
|同一推荐结果|390 宽下标题、标签、得分、两个动作并排|第一行名次和标题，下一行来源与解释，再下方分数、动作|选乙。保留对象、理由与按钮，桌面仍可逐行比较。长 JSON 另开面板|
|追踪|直接浏览器请求 Tempo 或上传任意请求体|本标签内有限摘要，获配后按用户点击进入可信 Grafana|选乙。无新增凭据、跨域读取或后台发送。真实 span 另有服务端授权要求|
|调试执行|全局关缓存、失效所有查询|仅对显式运行创建新批次，静态物料独立缓存|选乙。副作用型 GET 不被网络恢复、标题重试、跨页查看记录自动触发|
|身份与草稿|每个键手写身份前缀|身份代次变化清 Query 并重置业务树，保留已具备的权限快照与曝光撤销|选乙。避免漏掉弹层、本地状态，续期同主体不误清|
|写与报表|假设原子保存、缺值补零|快照、草稿、逐项回执、回读分开；口径不全降级|选乙。与现有服务端逐项命令和旧 CSV 兼容|
|界面风格|全套换栈重画|保留品牌蓝和业务色，背景减弱、实体信息面、标题与留白收敛|选乙。提高数据密度与可读性，复用主题，保留原路由与已有训练成本|

## 信息架构、组件树与视觉

- /login → /callback（OIDC）或演示登录 → 已校验的 returnTo 或 /overview。未知路由保持原处理。USER 可进入总览、用户 360 和七个普通调试页，ADVERTISER 另有广告与报表，ADMIN 再加诊断、告警、作业、实验、桶、冷启动和新 /observability。菜单、⌘K、总览入口、直链分别核对。广告对象操作仍逐次以服务端为准。
- /recommend、/search、/search-ads、/feed、/query、/recall-lab、/strategy-lab → 参数草稿 → 真实执行 → 结果、解释、追踪。管理员从结果按 trace 进入观测页，按 ID 筛选，无 ID 可按时间和接口找。进入观测页不重新发送业务请求。浏览器重新进入既有自动查询页的行为需与显式重跑区分。
- /overview → /observability → /alerts → /diagnosis?source=… → /reports/data-quality 或 /ops。新诊断是新快照。/user360?userId=… 与 /user-interests、推荐以已查用户衔接。/bucket-board → /reports/ab-report?file=… 或 /experiment；当前配置与历史观测分区。/advertiser → /advertiser/:id → /advertiser/:advId/ads → /advertiser/ad/:adId，投放页 /advertiser/:id/report 可核对详情。/reports → /reports/:category，失效文件可回目录。
- 页面架构如下，名称为职责，尽量落在已有文件，避免无意义封装。

      ConfigProvider / App / QueryClientProvider
        AuthProvider → GlobalUserProvider → BrowserRouter
          RequireAuth → AppLayout → 侧栏或导航 Drawer、顶栏、命令面板
            ErrorBoundary / Suspense → RequireRole → PageHeader
              观测页 → 来源状态和异常摘要 → 指标与采样记录 → 请求过滤与表格 → 摘要 Drawer
              调试页 → DebugField → 生效参数 → ItemCard / Table → TracePanel / HistoryDrawer / ResultDiff
              管理页 → 筛选 / 状态 → 列表与详情 → Form / Popconfirm → 回执与回读
              分析页 → 文件选择 → 结论与限制 → ECharts → 原始表格

- DESIGN.md 先登记角色，再由 theme/tokens.ts、antdTheme.ts、index.css 映射。应用级间距采用 4、8、12、16、20、24；说明 13、正文 14、标题 20；控件 32、触控主入口 40；保持圆角 6/8/10/14。说明色对白底至少 4.5:1。品牌色仅承担主操作和选中态，状态用文字加图标。≥992 常驻侧栏，<992 抽屉且不覆盖桌面折叠偏好，<768 顶栏保留身份与菜单，调试对象独立一行，操作区可折行。长 ID 可换行和复制，专用表格内部滚动。Esc 只退一层，关闭返回触发点。无标题的加载与失败给明确原因和重试。

## 分步实施与验收

路径相对 console/src。每步依赖上一步的共享约定，完成后独立提交与验证。D1–D6 为本轮可直接实施的范围，后续扩展另列。

### D1 通用基础、身份与移动端（05、20–22、24）

补齐根 DESIGN.md、theme、index.css 和 console/scripts 令牌检查。改 App.tsx、router.tsx、components/{AppLayout,PageHeader,CollapsibleCard,CommandPalette,EmptyState}、funnel/FunnelBand、explain/ItemCard、hooks/{useAuth,useCommandPalette}、api/client。保留单一 ConfigProvider。不对既有全仓尺寸做无差别替换，新增样式从登记值引用。隐藏未消费的场景，已有 Sandbox 冻结字段保持原所有权。移动桌面切换清抽屉状态、焦点可达，IME 组词不导航。

切换开始立即撤销旧代次，撤销时清除查询、历史、摘要和页面草稿，未完成前不展示旧业务。失败回登录；跨标签以新凭据和身份同步；同主体正常续期保留队列，角色收紧重置。请求捕获发起代次，响应和 401 重试前核对，迟到回包不影响新会话。禁止用主体 ID、令牌、组织值作为可导出维度。反例为管理员开表单，切低权慢响应或失败，再收到旧 401。新会话无旧数据、旧弹层和错误重定向。登录流程保留 OIDC 既有回调和租户约束。

### D2 观测与证据关联（18、19、23、25–28）

改 api/{client,nav}、router、AppLayout、components/{RecFunnelHero,explain/TracePanel}、pages/project/{ProjectOverview,Alerts,Diagnosis}，新增 pages/project/Observability、请求摘要模块、配置与测试。

1. 使用 HTTP 层白名单记录已完成的推荐、搜索、广告检索、Feed、查询理解、物料与平台只读查询。只记稳定接口名称、结束时间、performance.now 差值、HTTP 状态或无响应、受控错误码、经格式过滤的 traceId/requestId。只保留当前标签当前主体最近 100 条内存，不存参数、路径对象号、原文、Cookie、证明、凭据和响应体。取消、认证、计费写和旧代次均不入库。仅 ADMIN 可查看汇总。明确显示“浏览器请求耗时”，不计算伪服务端 P99。暂停采集、清空、筛选与查看不得产生业务请求。选中项被淘汰时关闭或明示过期。
2. 界面首行显示异常服务、时间、手动刷新和入口；随后推荐 P99、平均耗时、QPS、广告 P99 及本次查看期间的采样变化，最后请求记录与详情。健康和指标独立复用现有查询键、15 秒刷新，最多保留 40 个本页采样点，按 checkedAt 去重，缺测不补零，失败提示最近一次成功时刻或未知。无后台额外轮询器，不根据展示色自行定义 SLO。GET /api/console/system/{overview,health,metrics} 使用 SystemOverview、ServiceHealth[]、SystemMetrics。available=false 与请求失败、可用但 null、真实 0 分别显示。总览手动刷新三项。点击 /alerts 的来源到 /diagnosis 只匹配 service 或 service: 前缀、latency、data-quality；错误、加载无绿色零。
3. 展开调试面板才格式化脱敏 JSON。合法非全零 32 位 hex 显示“可尝试在 Tempo 查询”，8 位降级值仅本地辅助，缺失不伪造。优先用站内导航 state 传筛选，避免写入分享链接。可选 VITE_GRAFANA_URL 仅由部署方配置可信 HTTPS 基址或本机 HTTP，拒绝凭据、query 和 hash。ADMIN 主动点击才外跳，隔离 opener 与 referrer，仅发送合法 trace 候选或固定仪表板路径，无配置保留复制。Grafana 自行鉴权，未命中不能断言请求没有发生。
4. 测试无 trace、短号、完整 ID、失败 trace、用户输入伪造 ID、关闭采集、越界淘汰、筛选清空、无权直链、登录切换、指标断点、排查返回。默认不开外部连接。

### D3 调试、画像、物料和回传（01–03、06–11）

改 hooks/{useDebugParams,useUrlParams,useRequestHistory,useItemMeta}、api/{ads,types,items}、pages/online 七页、ColdStartInterests 和 project/User360，保留现有 queryKeys 与曝光专项模块。默认初次加载，点击及历史重跑每次创建同轮快照，不把序号写进 URL。不自动重连重放。请求进行时合并重复点击；A/B 双请求同批比对，错误仍可再次执行。按现有上下限校验深链数字，非法回退默认。历史仅记录成功请求，最近 20 条中最多选两条。筛选通道后仍取原位次。元数据以 ID 去重排序、单批 ≤200、受控串行，GET /api/console/items?ids=… 失败不重跑召回，可只补查标题。

GET /api/search-ads → userId、requestId、ads，动作固定快照，草稿有差异显式禁止回传；POST /api/ad/{click,conversion} 带 requestId、adId、userId，仅提示接口接收。POST /api/ad/outcome 带 eventId、advertiserId、userId、objective、value，true 新增，false 重复。用户可见确认对象与可能影响，操作互斥、丢响应不自动重发或换号；没有可靠回查时提示人工核对。安全整数或精确文本才可提交。线上不能以测试为由写计费。其他曝光 Sandbox 继续用原队列。

画像 GET /api/console/user/{id} 与兴趣 GET /api/user/{id}/interests 同一已查用户。兴趣 POST 为类目数组，空数组有效，冻结用户和列表，回执 ok 与用户匹配再回读，不覆盖其他对象，失效同用户兴趣。用 1→2→1、晚到、保存失败、空列表验证。返回推荐必须显式关注新旧快照。

### D4 广告管理（04、16、17）

改 components/adv/{CreativePanel,BidwordPanel,AdBillingFields,statusTags}、pages/adv/{AdvertiserList,AdvertiserDetail,AdList,AdDetail,AdvertiserReport} 相关消费者、api/types 和 e2e/advertiser-workflows。复用 advertiserIds、useAdvertiserPermissions。GET /api/advertiser 和 /{id}/ad 返回完整授权数组，按名称/标题或 ID 和状态筛选，条件页码写 URL，明确本次返回集合；详情返回恢复定位、删除末页回退。删除确认展示具体对象和后果。开户预算必填非负，竞价词出价正数，OCPC/OCPM/CPA 要正目标值，区分“省略保持”与定向字符串 0 清除。创意 POST /api/advertiser/ad/{id}/creative 与 PUT /api/advertiser/creative/{id} 使用 active/paused，新增默认 active，未知不替用户启用。编辑出错保留内容，权限回收关闭提交；ID 大于安全整数以文本传递。测非法值请求数零、重复标题、精确 ID、错误后修正。

### D5 实验、桶与报告（12–15）

改 online/ExperimentConsole、experiment/BucketBoard、components/experiment/{abReport,AbSignificancePanel}、reports/{ReportsIndex,ReportViewer}、components/reports/{ReportCompare,viz/AbViz}、charts/EBar。GET /api/experiment 的 staticLayers 已合并覆盖。开关即时 POST，清除 DELETE /override 有确认，权重按层冻结整数变更项并串行 POST /{layer}/{variant}/weight，首个非确认停止；同一时刻一组写，显示已确认、需核对、未发送与回读结果。不把一次回读当成原子保证。保留未确认和其他层草稿，失败可先重新读取。改测试先编辑再保存。

GET /api/console/report/index 成功后校验类别和文件，GET /api/console/report/file?name=… 只取索引允许项。分开索引失败、错链、分类空、文件失败、对比部分失败；对比模式按六类能力开放，K 同源，质量趋势先校验检查状态，PSI 不混窗口。桶页与原报告互通，当前配置不冒充历史配置。显著性需唯一基线、可比较数据、有效列，旧格式不下统计结论；显著正向最高只从胜出集合取，层汇总标示包含显著桶。测试旧五列、零基线、单桶、混入不显著大值、质量失败和真实零。

### D6 验证、发布与回滚

- 每个可渲染批次先执行令牌检查，生产构建预览，对受影响页面检查桌面、手机和变化断点两侧，实际操作并查看截图。无新文档横滚，按钮可见可点，桌面菜单偏好、局部表格滚动、权限入口未回退。测试反例见各步。覆盖真实请求参数和次数，保留 mock 边界说明。
- Node 20 同 CI，npm ci、npm run lint、npm run typecheck、npm run test:run、npm run build、CI=1 npm run test:e2e。新回归使用隔离响应，保留公用错误码、广告和沙箱默认关闭专项；独立开关构建与真实依赖验证另记范围。记录分包、失败项、截图与未验证依赖。任务分支核对最新 main、提交清单、差异和 CI，禁止触发部署。
- 风险为旧会话回包、移动样式影响全局、误重试、外链配置错误及报表历史口径不同。按 D5→D1 反序 revert，或重新构建上一已验证前端。删除 Grafana 配置即可禁用外链。UI 回滚不撤销已有业务命令，未知结果按原业务 ID 核对，不用重发替代回滚。

## 继续推进的产品能力与前置条件

以下为后续独立增量设计，不作为现有 API 或本轮开关变更。按收益、风险和基础依赖排序。

|顺序 / 用户|具体交互与边界|契约、失败处理与验收|
|---|---|---|
|E1 值班员，分布式调用明细|在请求抽屉点查看调用树，上方总耗时、最慢服务和错误段，下方按开始偏移绘制跨度，旁列同内容表格。异步并行时间不相加，缺父节点单列|建议新增受限 BFF GET /api/console/traces/{traceId}，仅管理员且服务端校验作用域，返回脱敏 service、operation、spanId、parentId、start、duration、status、truncated，最多 300 段。限制时间、并发和审计，不转发任意查询。无权、未采样或过期、不可用、截断分开。隔离环境正采样验证网关→编排→gRPC 父子关系和跨主体拒绝|
|E2 平台负责人，指标历史与 SLO|运维页切 15 分钟、1 小时、24 小时，对齐吞吐、失败率、P95/P99、饱和度与发布点。点击异常区段保留时间窗到告警和采样详情|建议受限 GET /api/console/system/series，固定指标、服务、时窗枚举，后端执行预审聚合，≤360 点，返回单位、实际窗口和覆盖率。缺点断线，零分母未知。错误预算需产品确认可用性目标、排除项和统计周期；不可硬编码阈值或开放 PromQL|
|E3 前端负责人，真实用户体验|按规范化路由和构建版本看首屏、交互、布局偏移、接口失败及前端异常。先本地测基线再设阈值|需批准采集范围和保留期、同源批量接收端、采样和丢弃预算。只发路由模板、版本、指标分桶、错误类别，不传 URL、输入、原文堆栈、ID 或证明。禁用时零上传，断网丢弃不阻塞业务；按真实终端验证|
|E4 值班团队，事件与日志|告警快照升级为事件列表→详情→认领/移交/恢复，支持按时间和合法 trace 检索脱敏日志，回原来源|需稳定事件号、去重键、版本、处理人权限、审计与脱敏日志后端。版本冲突回读，恢复后保留时间线。两个操作者并发仅一方认领成功，当前只读告警禁止伪造处理中|
|E5 广告运营，可靠操作查询|有命令编号时分开显示业务执行、传播、核对状态。超时按原编号查，禁止自动创建新编号|先验证 CatalogWriteRouter 可靠模式和权限；开户 GET /api/advertiser/catalog-commands/{cmd}，其余 /api/advertiser/{id}/catalog-commands/{cmd}，遵守命令头和 owner 约束。默认关闭不启用，未知不当成功，无权不展示内容。大集合服务端分页须新增范围和排序契约|
|E6 实验负责人，决策复盘|桶大盘选历史文件与配置版本对照，展示原始及 CUPED 调整 CTR、方差变化、跨组人数，标出何时实际生效|已有 CSV 的 cuped_status 明确生效才展示调整结果，其他说明不可用。历史配置需版本关联，批量放量需条件版本和原子提交。验证旧 CSV、未生效仍有数值、过去版本与当前不同、冲突不覆盖|
|E7 工程团队，性能持续改进|按路由记录冷加载传输、长任务、表格和图表首次可操作时刻，比较相同数据与设备的分位数|测到瓶颈再试 echarts/core、长表虚拟化与按需图表，核对导出、缩放、键盘定位和加载失败。保持原 lazy 边界，未测得收益不承诺提速|

## 独立评审记录

2026-12-29，五方向审查完成后，独立评审批准 D1–D6 的技术方案。用户已在本次任务中授权设计完成后开始实施。采纳评审补充条件：HTTP 完成与业务成功分开；仅常驻 app 进入在线率；健康与指标各自标时；清空、暂停和身份撤销阻止在途记录回填；站内关联只传临时序号；令牌解析前后核对代次；从观测返回尽量复用已执行快照；同步构建参数文档。E1–E7 为后续提案。实施中验证的历史报表跳转和图表按需加载已记录在交付页，未开启新增服务。
