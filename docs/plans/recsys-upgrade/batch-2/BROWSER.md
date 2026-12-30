# 浏览器链路、交互状态与接口

[第二批入口](README.md) · [原控制台设计](../CONSOLE.md) · [实际路由](../../../../console/src/router.tsx) · [构建开关](../../../../console/src/config/features.ts) · [视觉规范](../../../../DESIGN.md)

## 范围与实现位置

本批以真实登录、独立进程、实际请求和业务结果为目标，不新增产品路由或菜单。优先补测试和观测，证实用户路径有缺陷才修改对应组件。04/07/08、10/11/23、13/22 主要看服务证据。页面不发迁移、灾备或训练命令，不能用仪表盘替代逐笔结论。18 的广告回执用独立受权 API 验证，不能声称本人页已有广告可见测量。仅拟定测试，产品 UI 实施仍按 [项目约定](../../../../AGENTS.md) 和 frontend-design 技能复核。

```text
console/src/main.tsx → QueryClient / AuthProvider / GlobalUserProvider / BrowserRouter
└─ App.tsx
   ├─ /login、pages/CallbackPage
   └─ RequireAuth → AppLayout(key=epoch) → router.tsx → lazyPage
      ├─ pages/me/PersonalFeed → ContentCard、usePersonalVisibility、useSessionSignals
      ├─ pages/me/Preferences
      ├─ pages/me/PersonalSearch → PersonalFeed(search) → SearchSuggest、ImageSearch
      ├─ pages/project/Observability → ServiceHistory、TraceTimeline、TraceEvidence
      ├─ AlertsPanel → IncidentList → IncidentDetail → IncidentLogs
      ├─ ReportViewer、BucketBoard → ReportBasis、ExperimentContext
      ├─ pages/online/ExperimentConsole → VersionEditor
      └─ pages/adv/pilot/Operations → Access → Commands → Finance
```

- 复用 `api/scoped.ts`、`hooks/useScopedIdentity.ts`、`components/ScopedPanel.tsx`、`components/CommandReceipt.tsx`、`hooks/useVersionReceipt.ts`。本人用 `api/personal.ts`、`api/personalSearch.ts`、`exposure/personalReceipts.ts`，按身份、来源、会话区分。身份变更清旧数据，丢弃未完成请求的迟到结果。禁止共享本人、管理和财务请求队列。
- 保留 [原无拦截脚本](../../../../console/e2e-authorized/authorized.spec.ts) 和 [原专属配置](../../../../console/playwright.authorized.config.ts)。拟增 `console/e2e-batch2/{identity,personal,search,observation,experiment,catalog,finance}.spec.ts`、`fixtures.ts` 与 `console/playwright.batch2.config.ts`。专属配置限定本次回环 URL、Chromium、一个 worker、零重试、关闭 trace/截图/录像。检查默认 Playwright 匹配规则，不能让一般回归误连身份端。
- 由 [W0](LAB.md#bootstrap) 驱动导出本次预览地址和临时身份，按组织及能力分别构建。`VITE_AUTH_MODE=oidc`，`VITE_CONSOLE_FEATURES` 仅列本组所需键。原脚本禁用 console、advertiser 端口和 tracing 且没有 personal-sessions。新组合必须提供真实回环端口和对应用例的服务开关。逐页验证网络落点，不能只查前端环境变量。登录不录屏，不输出请求头。fixture 只做登录操作、读取真实响应状态和关联号，不使用 page.route、伪登录、本地替换响应或伪造服务端时间。
- 流程按场景分批。现有 Playwright 单测 90 秒、Python 和 Java 各有外层等待，不能把十分钟墓碑与十五分钟观测窗绑在同一登录用例里。先由服务端驱动准备真实窗口，页面在目标时刻取证，离页后由驱动继续核对。页面层动作有界，超时保留已提交原号。

<a id="flows"></a>
## 本人流

|编号、入口和构建键|操作与接口|必须看到的结果及反例|
|---|---|---|
|14、15　`/me/feed`，personal|访问深链 → 选择组织 → 统一登录 → `/callback` → 回到受权页。GET `/api/me/preferences`。登出换人、双标签、过期续期、未绑定及撤权|未登录不取敏感数据。无绑定、会话过期、无权与空内容分开。A 的卡片、原号和离线事件不在 B 重现。本人路径不发送管理端体验数据|
|15、07　同页、`/me/preferences`|PUT/GET `/api/me/deliveries/{id}`，FEED 传 scene、size、可选 sessionRef。返回 operationId、deliveryId、state、策略和各项资格。按 [回执字段](../QUALITY.md#personal-receipts) PUT/GET `/api/me/receipts/{id}`|加载、COMPLETE、PENDING、PAUSED、空、失败、撤权。可见前失焦、切后台、屏蔽确认、返回缓存页重置连续计时。原号未知只查回，点击与可见不重复。屏蔽后刷新和返回均不漏出|
|35　同页加 personal-sessions|规则允许且用户主动开启。PUT/GET `/api/me/sessions/{id}`，OPEN 或 CLOSE+sessionRef。下一页携引用。PUT/GET `/api/me/session-events/{id}` 传 sessionRef、正序号、deliveryId、itemId 字符串、kind、occurredAt、durationMs、visible、focused|前台展开 5 秒、离线再连、切标签、到期退出、撤权关闭与新设备。检查有资格才发。无信号、未同步、已同步分开核。搜索页不自动启用会话|
|38～40　`/me/search`，personal-search，联想加 personal-suggestions|输入拼音、结束组合、键盘选项、再确认。POST `/api/me/suggestions`，提交另用 SEARCH 交付，包含 query 或 imageRef|260 ms 防抖。组合中和结束后 70 ms 内的 Enter 不误提交。旧响应迟到不替换新词。零结果修改原词，纠错必须本人确认。返回只恢复同一身份下短时状态，不持久化查询|
|41　同页加 personal-images|GET `/api/me/image-examples`，选样板 → 预览 → 取消或确认，PUT `/api/me/images/{id}` 仅样板 PNG/JPEG 二进制。GET 同号，DELETE 同号。READY 后再主动检索|取消前无上传。PENDING 不能检索，READY 才有 imageRef，EXPIRED/DELETED 清预览。上传丢响应原号查，移除期间不复用，保留文本入口。检查卸载和换人释放临时 URL|

本人命令 ID 使用规范小写 UUID。401 按当前登录流程恢复，403 清理受限显示，409 不覆盖旧结果，429 停止连发，503 保留可恢复入口。命令状态以服务端回执为准，禁止仅凭 HTTP 成功色或客户端点击计数判定。用户动作没有生成请求时同时核服务端增量为 0。

<a id="management"></a>
## 管理与广告主流

|编号、角色、路径|开关与 API|正常、冲突与退路|
|---|---|---|
|17　ADMIN / ADVERTISER，`/advertiser` → `/advertiser/:id` → 广告详情|catalog-pages、catalog-commands，写另需 catalog-writes。能力、命令头和查询遵循 [目录协议](../../console-renewal/CATALOG.md)|分页筛选、草稿、提交、回执、回列表。权限变化或游标冲突回首屏，超时按原号查询，发布中不能显示已生效。拒绝时不回落旧全量接口|
|19　ADMIN，`/observability`、`/diagnosis`、`/alerts?tab=incidents`|traces、series、incidents。动作加 incident-actions。同期证据另需 trace-assistant、trace-evidence。GET `/api/console/traces/{id}`、`/{id}/evidence`（同一 traces 前缀）、`/api/console/system/series`（service、metric、fromMs、toMs）|由已知追踪读树与固定窗口，保留筛选和来源时刻。无采样、部分数据、无业务量、越权分开，不假定跳页自动传递 trace。跨权限不展示旧树或日志|
|19　事件列表→详情→处置|GET `/api/console/incidents`、`/{id}`、`/{id}/logs`，POST `/{id}/actions` 带 commandId、expectedVersion、action，TRANSFER 带 assigneeId，GET `/{id}/actions/{commandId}` 查回，均用 incidents 前缀|认领冲突重读，移交前重验候选，恢复后历史只读。网络未知不重复提交，权限过期清明细。关闭动作仍可授权查回|
|12、20　`/reports/ab-report?file=…` → `/bucket-board` → `/experiment`|报告 ADMIN / ADVERTISER。桶和版本操作 ADMIN。experiment-history、experiment-versions、experiment-commands 分开。GET `/api/console/report/experiment-context?name=…`、`/api/experiment/versions` 及 `/{version}`，POST `/api/experiment/commands`，GET 同路径 `/{commandId}`|同一文件切原始/CUPED，回原始视图再进桶。版本编辑另读当前，APPLY 带 changes、CLEAR、ROLLBACK 带 targetVersion，均带 commandId 和 expectedVersion。409 保留草稿及差异。缺片不拿当前填历史。只关 commands 并封旧写。关 versions 会回 LegacyExperiment|
|45　ADMIN / ADVERTISER，`/advertiser/:id/finance`|pilot-finance，写加 pilot-finance-writes。GET `/api/advertiser/{owner}/operation-access` 后再读 `finance/accounts/{owner}` 及 commands、entries、statements。PUT/GET `finance/commands/{id}`。请求使用 [PilotFinance.Request](../../../../recsys-ad-common/src/main/java/com/recsys/common/ad/pilot/PilotFinance.java)|检查 ISOLATED、CNY。view/edit 与 finance_read/make/review 分权。经办申请、换主体复核、查渠道结果、核凭证日结。自审、版本过期、未知 404、受限存储、错 owner 深链和停发逐一验证。未授权不得请求账户明细|

命令回查机制按现状分别验证。事件和实验的内存回执刷新后用原号人工查回，资金按会话、主体、owner 与模块保留原号，无法安全留存时拒绝提交。敏感字段和金额意图不写 URL。页面返回、浏览器前进后退和切身份都要测。

## 开发顺序、验收与回退

先实现 14 登录及拒绝矩阵，再 15 本人连续可见与原号恢复，之后按前置补 17/19/20、35/38～41、45。先跑对应服务实链，再接浏览器，最后以隔离网络延迟复验慢返回与断响应。每例要有页面状态、实际请求计数及下游效果三方证据。前端替身用例只测视觉与边界。回退先撤写开关，保留授权回查与未决，禁止自动回到旧扣款或旧实验写入。

在 `console` 串行跑 `npm ci`、`npm run check:tokens`、`npm run lint`、`npm run typecheck`、`npm run test:run`、`npm run build`、`npx playwright install --with-deps chromium`，再按 [console-ci](../../../../.github/workflows/console-ci.yml) 跑默认、extensions、personal、performance 和 debug 构建。专属配置由驱动单独执行 `npx playwright test -c playwright.batch2.config.ts`。若修改实际界面，每轮用合成夹具检查 390、767/768、991/992、1440 宽度，核键盘焦点、长 ID、滚动、按钮重复点击、移动端抽屉、空态与无权限。脱敏截图、修正、复验。真实登录配置继续禁止录制。
