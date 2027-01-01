# 控制台 C · 搜索、推荐策略与实验

从 A 的 e29fa7f6 和 B 的 3351195a 接续。代码分支 feat/console-c。后端 6e84db45，前端 9d66f358，隔离验收 b470c3f2。未改共享服务或生产开关。

## 启用边界

- #05、#06、#07 使用前端 operations 和引擎 RECSYS_OPERATIONS_ENABLED。写入还要 operation-writes 和 RECSYS_OPERATIONS_WRITES。均默认关闭。要求已开启安全校验、正确网关路由、B 单组织部署绑定、ADMIN 及 console_operation 对 strategies/场景 或 search-rules/场景 的 view 权限。提交另需 publish。验收用授权模型位于 recsys-advertiser 测试资源，真实环境需另行配置。
- #14、#15、#17、#18 通过 operations 显示新增诊断。既有在线调试仍可能触发真实请求，仅在授权隔离环境运行。显式提交查询，搜索结果用文本节点高亮。导出在本地从已有结果中选取位次、物料号和得分。离开会话或切换身份后不能把调试历史当持久报表。
- #19、#20 使用 recall-decision、decision-extensions 或单独的 VITE_DEBUG_DECISIONS_ENABLED=true 验收构建，服务端需开启对应诊断且获授权。只有原始集合完整且同批时计算交集。普通双请求仅并列，分桶、实际策略、模型摘要与降级分别显示。一次成功不证明另一侧也执行成功。
- E03、E04 沿用 registry、readiness。按特征依赖、模型版本、目标成员、加载及实际采用逐步检查。无需给读取者开通注册写入。
- #23、#24、E08 分别启用 experiment-versions、experiment-commands、experiment-history。网关、引擎一致，命令与 bootstrap 互斥。初始化只用安全基线。部署 experiment-version 的 V001、V002 后再迁移 V003__guard.sql，独立审批方按组织、基线和完整目标冻结摘要提供有时效的证据。启用 RECSYS_EXPERIMENT_VERSIONS_GUARDS 后才可验证多臂放量。未成熟、触线、过期、错目标或缺证明一律拒绝。审批表不由控制台写入。模型准入另验成员与制品，无法验证的排序策略禁止提交。回滚追加新版本，重新校验目标，完成后仍须检查每个实例采用状态。

## E、F 读取与复验

1. B 的 PREVIEW 投影使用 ops- 批次，一批一个场景、一个截止窗口、一个兴趣及最多 100 条可用物料。合成输入见 scripts/console-business/operations.sql。只披露 approved 且完成至少五次的词，超时独立展示。只允许词典内改写。每场景当前只有一条生效规则。真实低频阈值和词表仍须业务审批。
2. /api/console/operations 下 GET samples 和 GET strategies 或 search-rules 读取批次、采用版本及重算结果。POST 对应域的 preview 纯内存重算。PUT commands/{UUID} 在锁内重验预览、期望版本、权限和原因。超时按原号 GET 查询，冲突重读再预览。v0 表示初始配置。发布只改变冻结样本执行器，未接线上流量。搜索按批准标签匹配，推荐按热度与兴趣、排序和类别重排执行。该结果不可解释为线上模型实测。
3. #07 同一批截前三位。覆盖率为返回数除目录数，多样性为类别数除返回数，重复率为已见数占比，长尾为流行度不高于 0.1 的占比，新颖性为负 log2 流行度的均值。零分母不填零。时间和场景取自批次，比较的是版本重放。未提供跨窗口线上收益估计。
4. GET experiment-series 按 ab-report 文件精确匹配 series- 投影，要求实验和该文件读取权。分配、实际采用、有效可见和成熟量独立，原始趋势与 CUPED 报表分列。投影由外部提供，缺失时不得推断零值。
5. 在独立环境执行 bash scripts/test-console-business.sh -o。使用真实 PostgreSQL、Java 控制器、浏览器和夹具身份。控制台模拟验收使用 npx playwright test -c playwright.operations.config.ts。冻结排序测试在构建和 Playwright 两步都要传 VITE_DEBUG_DECISIONS_ENABLED=true，结束后恢复默认构建。

## 集成与回退

D 从相同 B 基线独立开发。合入时由单一集成者核对 console/src 下 api/nav.ts、api/types.ts、auth/portalLaunch.ts、components/AppLayout.tsx、config/features.ts、router.tsx 及根进度记录，检查权限测试资源、网关与 compose 开关，重跑令牌、路由、默认与扩展测试及性能预算。不得用另一工作树的未提交文件覆盖。

先停服务端运营写和实验命令，保留原号回读与审计。已发布配置通过已授权的新命令回滚，检查实例和回退原因。再关闭入口、诊断和读取，必要时恢复 B 构建。保留审批、版本、批次和回执，不删除表，不绕过模型保护。

## 验证记录

本机证据目录为 ~/Downloads/recsys-C-3351。以下区分隔离实测、模拟数据和待复验内容。

- red 记录缺模型准入仍可激活的失败。focus 修复后通过，覆盖实验版本、模型注册、报表上下文、真实诊断隔离和网关边界。admission 记录双实例 ONNX 准入和恢复。上述记录早于最终审批补强。localtest 使用同一套已编译测试、JUnit Platform 与缓存的 PostgreSQL 镜像，实际运行 10 项，9 项通过，含目标摘要、过期证据、缺少准入、并发单胜、原号重放和回滚。双成员就绪断言失败，详见单项复验。未调整 15 秒有效期。
- first/shots、lab3、contract-lab 为早期真实 PostgreSQL 和控制器联调。run5/shots 为补强后的 390、767、768、991、992、1440 浏览器截图。1440 回滚成功后效果页请求超时，failure 截图保留。权限为夹具，不能用这组证明实际授权链。
- mocks2 是浏览器模拟截图，7 项通过。default 首轮 75 项通过、一个截图超时，default-retry 该文件两项通过。extensions 46 项、decisions 4 项、personal 8 项、serving3 独立同批构建两项通过。restore3 恢复默认构建。lint、类型检查、主题令牌及 perf3 通过，登录页 gzip 379542 字节。
- checks 和 rechecks 为跨语言契约、运行配置、公开错误和持久化边界等静态检查。未封装模型的检查不作真实推理证据。verify 首轮发现查询预览契约变化，修复后 verify2 中 QueryPreviewTest 通过。verify2 和 pg-final 后续分别卡在 Docker 枚举镜像，保留 stall 线程栈后终止对应测试进程。全量 clean verify 未通过。

## 最终专项复验

- a19736e8 仅调整隔离测试连接管理。每例独立 schema 或独立临时库，连接池上限 4，不修改线上配置、超时或断言。pg-pool 运行 ExperimentVersionPostgresTest 全部 10 项成功，零跳过。连接池关闭时有等待补充连接的警告，测试进程已经退出。
- lab7、run7/shots 和 run7/service.log 覆盖 6 种宽度与 75 张截图，包含 B 原有流程及写入。复用已通过的 BusinessPostgresTest 类路径，重编译测试夹具、控制器和 Lab 后执行脚本中浏览器和 HTTP 部分。策略发布 v1，回滚新建 v2。规则并发仅一次成功，命令 5b272677-8d45-4aea-851c-dacf090dfd37。同号、冲突、低频、批次与报表引用断言通过。
- authz-local/result、accepted.log 为相同 SDK、权限服务制品、SpiceDB 与 console-resources 的独立联调，含策略场景的 view、publish。为避开 Docker 镜像枚举停顿，本轮专项用临时 Testcontainers 拉取策略直接使用本机缓存的指定镜像，保留真实容器和清理机制。未把策略写入仓库或全局配置。
- test:run-final 首次 394 项中 377 项通过，17 项失败。vit-retry、vit-adv、vit-one、vit-last 在相同断言和原超时限制下逐步缩小失败范围，最后剩余一项也通过。分段覆盖全部用例，未取得单次全绿报告。
- 后续 vit-all 和 vit-serial 各通过 393/394，同一广告编辑用例超过 5 秒，vit-last 单项按原门槛通过。未改广告编辑器或测试阈值。auth-final 实际启动独立 Casdoor、签名服务和网关，浏览器两次停在 discovery-200，未证明 PKCE 登录闭环。
- c60c2cd6 仅调整自然和混排浏览器夹具的临时连接。原始脚本在 180 秒内未完成编译和启动，改用同一模块 Surefire 类路径和 JUnit Platform 直接启动已编译验收类，再执行原 Playwright 套件。nat-pool 5 项全部通过，核对真实 PG 唯一事实和原子待发 Outbox，未投递 Kafka。feed-pool 后端通过，浏览器 4 项通过，最后一项关闭独占 Chromium 超时。未开启真实采集或投放。
- feed-pool2 重新启动独立宿主，5 项全过，后端验收成功，覆盖最终位置、预占、捕获、自然事实和 Outbox。未启动外部消息投递。早前异常退出时按原脚本保留的临时浏览器配置未手工删除。

## 合入前尚需完成

在可稳定枚举镜像的环境中，用最新主线和本分支重跑完整 Maven、默认 Vitest 与隔离登录链。浏览器停在发现端点成功之后，根因尚未确定。需检查签名回调及撤权，不得将权限专项视为完整登录。未复验广告点击转化和对账专项。C、D 尚未合并复验，不可当作 E/F 的已签收基线。仅推送任务分支，无生产部署。
