# recsys 搜推广控制台 (console) — 独立前端

前后端分离后的**独立前端工程**:React 18 + TypeScript + Vite + Ant Design 5 + ECharts。是一个演示 / 调试台,把系统的搜索、推荐、广告三大能力 + 广告主后台 + 离线报表可视化出来。

> 与后端解耦:本工程有自己的构建/部署生命周期,不再由 Java 模块 `frontend-maven-plugin` 打进 jar。后端只提供 API。

## 架构:全站经网关 :8080 同源

前端用相对路径 `/api` 调后端,页面/静态资源/接口全部同源,**零 CORS**。

```
浏览器 → Nginx（容器）或 Vite（本地开发）
  ├─ / , /assets/*                → 本工程静态资源
  └─ /api/**  ──反代──▶ 网关 :8080 (recsys-gateway)
        ├─ /api/recommend|search|search-ads|feed|query|user|ad|experiment/** → rec-engine:8081
        ├─ /api/behavior/**             → behavior:8082
        ├─ /api/advertiser/**           → advertiser:8083
        └─ /api/console/report/**       → recsys-console:8090  (离线报表读取)
```

## 本地开发 (dev)

使用 Node.js 20.19+（20.x）、22.13+（22.x）或 24 及以上。新环境推荐使用 22.x 或 24.x。20.x 仅保留兼容性验证。首次运行或依赖升级后在 `console/` 执行 `npm ci`。Vite 保留原产物的语法目标。可靠目录和版本提交还要求浏览器支持结构化克隆及安全上下文中的随机 UUID。

**整栈开发**。在仓库根目录运行 `scripts/dev-local.sh up`，由脚本启动 dev_infra 依赖、应用服务和控制台 Nginx 容器。按脚本输出访问前端。入口优先使用中央注册表的 `RECSYS_UI_PORT`，独立检出默认 9095。运行前核对本机配置及 Compose 项目，该命令会清理同项目的孤立容器。环境准备见 [本地运行](../docs/08-本地运行.md)。

**单独启动热开发**。以下示例假设网关已按默认 OIDC 模式运行，前端端口空闲。Vite 只代理 `/api`。直接启动时按实际环境传入端口和网关地址，它不会读取仓库外的注册表脚本。

```bash
cd console
npm ci
VITE_AUTH_MODE=oidc RECSYS_UI_PORT="${RECSYS_UI_PORT:-9095}" \
  RECSYS_GATEWAY="${RECSYS_GATEWAY:-http://localhost:8080}" npm run dev
```

- 如果容器已占用端口，选择空闲且已登记的入口。OIDC 需要放行该源的 `/callback` 和 `/login`。使用演示网关时须切换为 `VITE_AUTH_MODE=legacy`。
- `RECSYS_UI_PORT` 接受 1 至 65535 的十进制整数。指定后遇到占用会报错退出，显式 `--port` 可覆盖有效的环境值。单独执行 `npm run dev` 且未传端口时保留 Vite 的 5173 起始端口，以终端输出为准。构建和预览不使用此开发端口。
- 共享脚本 `scripts/dev-local.sh frontend` 会尝试停止容器并按监听端口终止进程，还会根据 `GATEWAY_PORT` 重设网关地址。它会复用已有依赖目录。在共用机器上建议直接使用上面的 Vite 命令。

## 认证模式(VITE_AUTH_MODE,构建期烘焙)

| 模式           | 登录方式                                      | 网关侧开关(必须成对!)       |
| -------------- | --------------------------------------------- | --------------------------- |
| `oidc`(Docker 默认) | **Casdoor 统一登录**(确认租户后走授权码+PKCE) | `RECSYS_EDGE_CASDOOR=true`  |
| `legacy`(回滚) | 演示账号(admin/advertiser/user,密码=用户名)   | `RECSYS_EDGE_CASDOOR=false` |

```bash
# 本机 Casdoor 与 OIDC 网关可用时，使用已登记的前端端口
VITE_AUTH_MODE=oidc RECSYS_UI_PORT=9095 RECSYS_GATEWAY=http://localhost:8080 npm run dev
```

oidc 会话由 oidc-client-ts 自管(sessionStorage,关标签即清、refresh_token 静默续期);角色从
access_token 的 `groups` 解(admins→管理员、advertisers→广告主,与网关映射同源);顶栏隐藏 demo
身份切换、登出走 Casdoor 单点登出。相关变量见 `.env.example`;模式错配(前 oidc+网关 legacy 或反之)
表现为一直 401,先核对两侧开关。设计与边界见 `docs/plans/console-oidc-0716/FINAL_PLAN.md`、`docs/09`。

### 公开能力门户入口

统一门户应链接到 Recsys 自己的租户登录路由，而不是直接拼 Casdoor authorize URL。正式入口使用：

```text
https://recsys.example.com/login?returnTo=%2Foverview
```

页面先让用户确认 Casdoor organization。Recsys 当前仍是单租户系统，只接受 `VITE_CASDOOR_ORGANIZATION`（默认 `recsys`），并要求 `VITE_CASDOOR_CLIENT_ID` 以 `-org-<organization>` 结尾；该值还必须与网关 `CASDOOR_ORG` 一致。其他租户尚未完成内部 token tenant claim 和数据隔离，页面会 fail-closed 阻止跳转，不能只改前端变量来“开启多租户”。

兼容旧书签的 `source=portal&auto=1` 分支仍会在 OIDC 模式下一次性调用既有 `signInOidc`，由当前 origin 保存 state/PKCE；统一门户的新 catalog 不再使用它。legacy、重复控制参数不会自动跳；`returnTo` 只接受站内单斜杠路径，非法值回退 `/overview`。聚焦回归：`npm run test:run -- src/auth/__tests__/tenantSelection.test.ts src/auth/__tests__/portalLaunch.test.ts src/pages/__tests__/LoginPage.portal.test.tsx`。

## 构建 / 部署 (prod)

构建产物输出到 `dist/`，由 **Nginx 同源托管并反代 /api 到网关**。容器构建阶段使用 [Node 24 Alpine](https://hub.docker.com/_/node)，最终镜像只带 Nginx 和静态产物。`console-ci` 中的 [checkout](https://github.com/actions/checkout/releases/tag/v7.0.1) 与 [setup-node](https://github.com/actions/setup-node/releases/tag/v7.2.0) 使用 Node 24 运行，项目的前端兼容性测试保留 Node 20，沙箱使用 Node 22。参见 [Node.js 支持周期](https://github.com/nodejs/Release/blob/main/schedule.json)。

以下构建和单容器命令在 `console/` 下执行。若热开发占用同一端口，需先为其中之一指定空闲端口。

```bash
npm run build          # → dist/

# 方式一:容器化(推荐)
docker build -t recsys/console .
docker run -p "127.0.0.1:${RECSYS_UI_PORT:-9095}:80" \
  -e "RECSYS_GATEWAY=http://host.docker.internal:${GATEWAY_PORT:-8080}" recsys/console
# 默认打开 http://localhost:9095
```

也可在仓库根目录用 Compose 启动应用和控制台。先确认已有 `dev_infra` 服务与外部网络（默认 `dev-infra`），并核对端口映射。`console` 依赖 `apps` 中的 `gateway`，须同时启用两个配置。可以只校验配置，再按需启动。

```bash
docker compose -f docker/docker-compose.yml --profile apps --profile console config --quiet
docker compose -f docker/docker-compose.yml --profile apps --profile console up -d --build
```

`RECSYS_GATEWAY` 决定 nginx 把 `/api` 反代到哪:宿主机网关用 `http://host.docker.internal:8080`,同容器网络用 `http://gateway:8080`。见 nginx 模板 `default.conf.template` 与 `Dockerfile`。

## 页面

- **平台运维**:`/overview` 系统总览 · `/user360` 用户 360 · `/observability` 链路观测 · `/diagnosis` 一键诊断 · `/alerts` 告警 · `/ops` 热配置/作业状态
- **在线调试台**:`/recommend` `/search` `/search-ads` `/feed` `/query` `/recall-lab` `/strategy-lab` `/user-interests`
- **实验与增长**:`/experiment` 分层 A/B(含广告层) · `/bucket-board` 桶对比大盘
- **广告主后台**:`/advertiser`(列表/建)→ 广告主详情 / 广告列表 / 广告详情(审核 + 计费/定向 + 创意 + 竞价词)/ 投放报表
- **离线报表**:`/reports` 总览 → `/reports/:category`(eval / ab-report / ad-report / data-quality / ad-quality / attribution / delay / bandit)

所有已登录角色可进入总览、用户 360 和除冷启动兴趣外的在线调试页。ADVERTISER 另可进入广告主和报表。ADMIN 还可进入运维、冷启动兴趣和实验页。菜单、⌘K 和深链按角色限制入口，服务端须独立校验资源权限。

前端 DTO 与 Java record 手工对齐,见 `src/api/types.ts`(实验/广告枚举以服务端为准)。E2E 烟雾:`npm run test:e2e`(Playwright,登录页可独立于后端)。

### 广告后台接口兼容与操作权限

广告管理接口保留原数字 ID，并增加 `adIdText`、`advertiserIdText`、`creativeIdText`、`idText` 等精确字符串。浏览器优先读取文本，路由与写请求全程使用字符串；只有安全整数的旧响应可以兼容，不安全数字会提示数据异常，防止误操作其他记录。先部署兼容后端，再发布前端。

`GET /api/advertiser/permissions` 查询开户等平台操作，`GET /api/advertiser/{id}/permissions` 查询当前广告主的 `editAds/manageAdvertiser/reviewAds` 能力。按钮依据服务端有效权限展示；权限失败、身份切换或刷新期间关闭写入口，支持重试。权限查询沿用现有 disabled/shadow/enforce 策略，每次写入仍重新判权；本次不改变环境的权限模式。

广告详情分别展示启停状态和真实 `reviewStatus/reviewReason`，不把启用等同于已投放。修改广告的 `audienceId` 省略/null 表示保持，`0` 表示清除，正数绑定；界面清空定向会显式发送字符串 `"0"`。编辑或驳回失败保留草稿，创意/竞价词读取失败显示错误与重试。

专项验收：`npm run build && npx playwright test e2e/advertiser-workflows.spec.ts`，所有写请求由测试隔离，不修改共享广告账户。详见 [ADV-UI-01](../docs/plans/advertiser-console-fixes/PLAN.md)。

## CPC／CPA Sandbox

`/search-ads` 保留原模式。构建时设置 `VITE_SANDBOX_CLICK_ENABLED=true` 增加 CPC/OCPC 双条件交付，设置 `VITE_SANDBOX_CONVERSION_ENABLED=true` 增加 CPA 交付和 `/advertiser/:id` 业务事件面板。两开关默认 `false`，修改运行容器的环境变量不会改变已构建页面，需重新构建镜像。

```bash
docker build --build-arg VITE_AUTH_MODE=legacy \
  --build-arg VITE_SANDBOX_CLICK_ENABLED=true \
  --build-arg VITE_SANDBOX_CONVERSION_ENABLED=true \
  -t recsys/console:sandbox-actions ./console
```

上例从仓库根执行，认证模式须与网关一致。启用前按 [C11/C12 契约](../docs/design/enterprise-reliability/CONTRACTS.md) 装配后端；共享环境未就绪则保持默认关闭。展示交付/可见/结算要求 ADMIN，CPA 事件允许 ADMIN/ADVERTISER 角色进入，但每次 PUT/GET 仍须广告主 `edit/fullyConsistent`，旧管理权限或 disabled/shadow 模式不绕过此判权。

回执首次决定与资格当前资金状态分开显示；原 WAITING 事件可以查询到后续实收，额外重复事件自身不收费。发生时间、事件 ID 和证明提交后冻结，丢响应先查询原 ID；不要以新事件替代重试。人工证明只短期保存，确认/拒绝/过期/身份撤销清除，历史与下载脱敏。恢复已有业务事件不需要重新粘贴证明。

隔离验收：`python3 scripts/test-click-conversion-ui.py`（两种调用模式、真实 PostgreSQL/gRPC），真实授权脚本 `scripts/test-click-conversion-authz.py` 要求显式指定可信权限服务 jar、schema、本地 SpiceDB 镜像，不操作共享实例。详见 [交付证据](../docs/design/sandbox-click-conversion-ui/RESULT.md)。禁用时重新构建两开关为 false；镜像回退不撤销已经记账的业务效果，数据库无需回滚。

## 目录

```
console/
├── Dockerfile               # node 构建 → nginx 托管
├── default.conf.template    # nginx 同源托管 + /api 反代(envsubst 注入 RECSYS_GATEWAY)
├── src/
│   ├── api/            # 后端接口封装 + DTO 的 TS 镜像(types.ts)
│   ├── components/     # explain(可解释性)/ adv(广告主)/ charts(ECharts)/ reports
│   ├── hooks/          # 全局 userId/scene、调试台 applied 参数
│   ├── pages/          # online / adv / reports / project
│   ├── App.tsx / router.tsx / main.tsx
```

## 全站升级与验收

从 [页面审查](../docs/plans/console-renewal/AUDIT.md) 查问题编号，按 [实施计划](../docs/plans/console-renewal/PLAN.md) 了解路由、组件和接口取舍。复验命令、性能基线、构建警告和未验证边界见 [交付与验收](../docs/plans/console-renewal/RESULT.md)。新增样式遵循 [设计规范](../DESIGN.md)。

## 链路观测与证据边界

管理员可从平台运维或调试信息进入 /observability。记录仅覆盖当前标签页内白名单 GET，最多 100 条，不持久化、不上传。健康与服务端指标每 15 秒独立刷新，最近 40 个采样只在本页有效。浏览器往返不代表服务端处理时长。清空、暂停和换人后，旧请求不能补写此前记录。

可选构建参数 VITE_GRAFANA_URL 指向受信任的 Grafana HTTPS 基址（本机允许 HTTP），不含凭据、参数或片段，默认无外链。Docker 使用同名 build-arg。管理员点击后才发送候选 traceId 到配置的 Grafana，仍须 Grafana 自身授权。跳转采用 [Grafana Explore URL 结构](https://grafana.com/docs/grafana-cloud/learn-and-build/visualizations/explore/get-started-with-explore/) 和仓库预配置的 tempo 数据源。服务端默认 TRACING_SAMPLE 为 0.0，完整 ID 不保证有可查 span，8 位短号仅辅助本地排查，requestId 用于业务归因。接口、授权与实测范围见 [改进计划](../docs/plans/console-renewal/PLAN.md)。

## 第二阶段能力开关与联调

先核对 [服务端现状、缺口和逐字段协议](../docs/plans/console-renewal/INTERFACES.md) 与 [17 个拟议操作的 OpenAPI 草案](../docs/plans/console-renewal/PROPOSED.openapi.yaml)。Vite 只在构建时读取设置。`VITE_CONSOLE_FEATURES` 默认空，多个键以英文逗号分开。未知值不会开启任何同名之外的功能。只有部署方完成对应的授权、数据和开关验证后才能启用。`docker build` 可用相同名称的 `--build-arg`，修改后须重建，不向镜像传凭据。仓库默认 Compose 只传部分身份参数，未转发新增能力键、版本与采样率。要联调扩展请显式使用独立测试构建。

|键|入口和前提|
|---|---|
|traces、series|管理员链路观测中的调用树、历史指标。网关须给拟议的敏感 GET 单独配置资源授权|
|vitals|仅在已获准采集的管理端文档按需计算浏览器体验。无发送权限时数据仅限本标签页|
|experience-read、experience-send|统计读取、批量发送分离。发送另需 VITE_CONSOLE_BUILD（稳定版本，最长 48 位）和 VITE_EXPERIENCE_SAMPLE_RATE（0 至 1，默认 0），需先批准目的、采样率和保留期|
|incidents、incident-actions|事件与日志读取。动作另需第二个键和服务端 allowedActions|
|catalog-commands、catalog-writes、catalog-pages|目录原号回查、可靠写、授权分页。独立启用 catalog-commands 仅能回查并停用目录写入。可靠写须有回查、服务端就绪声明及强制拒绝旧模式的保护|
|experiment-history、experiment-versions、experiment-commands|按报告读取生效版本、版本编辑器与回查、条件提交。开启版本模式即停用原逐项写，停写可仅保留版本读取|

### 复验和性能预算

接口交接可单独执行 `uv run --script scripts/check-proposals.py`，核对提案、示例和开关。安装校验器后无需启动服务。

在 `console/` 中使用未启用额外功能的环境。默认测试和扩展测试分开构建。扩展构建独占 4179 端口，开启全部提案开关。一般场景在浏览器截获 API，未声明的请求使测试失败。调用树缓存头专项另启回环随机端口，提供同一构建和合成响应，直接核对接收到的请求。不要把测试构建部署到真实环境。

```bash
npm ci
npm run lint
npm run typecheck
npm run test:run
npm run build
npx playwright install chromium
CI=1 npm run test:e2e -- --workers=2
CI=1 npm run test:e2e:extensions -- --workers=2
npm run test:performance
```

如需对照三种浏览器，先完成同一份默认构建，再在 `console/` 执行下列命令。设置 `CONSOLE_SHOTS` 可保存断点截图，跨浏览器运行时按引擎名分目录。CI 默认仍只运行 Chromium，沙箱专项使用原隔离配置。

```bash
npx playwright install chromium firefox webkit
CONSOLE_CROSS_BROWSER=1 CI=1 npm run test:e2e -- --workers=2
CONSOLE_CROSS_BROWSER=1 CI=1 npm run test:e2e:extensions -- --workers=2
```

性能脚本用 Chromium 独立上下文读取本地构建，固定 1440 × 900 和合成样本。CI 每场景默认 3 轮，按实际请求的唯一 JS 文件分别 gzip 并求和，取最大值校验 14 项预算，同时验证交互断言。用 `CONSOLE_RUNS=20 npm run test:performance` 记录中位数和 P95，支持 1–50 轮。仅比较本地旧产物时可用 `CONSOLE_DIST=/path/to/old-dist CONSOLE_RUNS=20 node scripts/measure-console.mjs --measure-only`，不用于 CI。登录同时记录自动化找到提示文本后两帧的 `readyMs` 和浏览器内表单完全显示、控件可用且连续两帧位置稳定的 `formMs`。可选 `CONSOLE_DELAY_MS=100` 会给每个资源和接口独立增加 100 毫秒等待，用于检查串行加载。范围为 0–1000，默认 0，不模拟带宽限制和丢包。耗时含浏览器调度和自动化等待，不能代替真实用户测量。

回退先关闭上传和新提交，保留未决命令的只读核对渠道。
