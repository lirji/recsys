# 控制台 B · 业务管理与证据

2027-01-01，起点 `e29fa7f6`。A 的权限矩阵、封锁旧写、签名身份和单组织部署约定继续生效。远程 A 的 CI 与 console-ci 均成功。复核本机 A 的 return/results、realresults、revokeresult 与目录原号恢复记录，首次丢响应定位失败，复跑通过。

## 操作与验收路径

在一次性数据库以具备相应对象权限的管理员进入 `/dashboard`，选 UTC 2026-12-31 与 home。选择日期进入 `/events`，在第二页第 23 号事件进入用户 7，再进入物料 101。逐级返回时核对原行焦点、场景、批次及日期。再从 `/users` 按兴趣查画像，从 `/items` 按标签查物料。浏览器文档刷新后重新核权，内存草稿、原行和历史筛选不跨文档。敏感筛选在 POST 正文中传递。

|范围|入口和核对依据|
|---|---|
|#01、#09|指标、近七日、前日与上年同日读取同一不可变事件快照。选日期后只传批次和已选时间、场景。按当前授权范围重算，拒绝把收入估值、不可比日期和未成熟比例作为结果。|
|#02、#03|分类、标签、标题、ID、上下架、向量筛选。权威版本与索引分列。相似项按同分类且已上架选取。详情给最近十条内的统计和全部明细入口，召回仅显示来源记录。|
|#04、#22|按 ID、兴趣、行为次数和冷启动查询。冷启动定义为主库行为数为零。兴趣数组相同且非空的获权用户作为相似项。时间轴、画像与实时态单独读取。仅展示本人近期兴趣命令版本，缺少历史快照时只展示当前内容。|
|#11|操作审计单列。操作者按范围生成脱敏标记，只展示版本和结果摘要。已纳入本域及批准批次的外域摘要。未接入的域不能由无记录推断为无变更。|
|#13|系统总览保留现有模块图、命令和 API，首屏区分已配置模块、就绪服务和待核查数，实际通道以请求诊断为准。|
|#21|核对链接与顶栏用户。冻结类目匹配预览前后共用同一输入顺序。草稿按用户隔离，冲突回读保留草稿，显式按新版本预览后才恢复保存。预览不可用不调用 Feed。|
|E09|目录以 CATALOG_IMPORT 注册独立动作，和 RELEASE_AUDIT 复用 JobRecovery 校验。只处理权威库批准批次。每次确认在同一事务提交一行、检查点和回执，非末行自动暂停。支持原号重查、刷新后从本人近期回执找批次、续办和取消剩余行。原 MovieLens、CATALOG_CHECK 和离线执行器不受影响。|

## 数据与授权边界

- 仅支持已验证的单组织同库模式。使用 PostgreSQL 主库已有 item、item_embedding、app_user、user_behavior。增量迁移为 `recsys-console/src/main/resources/db/business/V001__business.sql`。在独立环境由迁移账号为 business_deployment 写入唯一 scope，必须与 recsys.integration.scope 一致。应用账号只读此绑定与 business_batch。投影账号只追加已核对的独立快照。不得更新同一引用下的事实，不得把两组织的主库合并。旧协议继续遵守 A 的独立部署要求。
- 浏览器的 VITE_CONSOLE_FEATURES 构建键为 business、business-writes、business-preview，默认关闭。使用既有 Dockerfile 与 Compose 参数。后端开关见下表，浏览器开关不能代替服务授权。未执行部署或共享数据库迁移。
- 网关和服务均要求 ADMIN。沿用 ResourceAccess.objectId(scope,id)。console_business 的 events、audit、users、items 分别授予 view，内容写另需 items 的 manage。事件和画像逐用户核 console_user/view，兴趣写另验 edit_interests，预览另验 diagnose。导入按 pipeline/CATALOG_IMPORT 的 view、validate、run、resume、cancel 分授。独占测试关系定义在 recsys-advertiser/src/test/resources/console-resources.zed。
- 浏览器查询用不透明游标。单页默认 20，POST 最高 100，按时间和稳定编号或编号排序。进程内最多保存 1024 个游标，换进程、权限变化或数据变化需回首批。物料列表由 PostgreSQL 按编号分页，每次查询都计算筛选结果的完整摘要，仅返回当前页和一条后续探测记录。其他域仍限制每域 5000 行，越界拒绝给出截断统计。大数据和多副本需先验证投影分区、授权批量化、共享游标和容量。
- 以有权限的只读接口和角色化菜单承载下钻。A 的调试用户上下文仍限安全整数，超出范围的用户号只显示文本。故障后不得按猜测生成新号重试。

|服务|配置与停止顺序|
|---|---|
|console-api|recsys.business.enabled 允许授权读取。recsys.business.catalog-writes 单独控制内容变更，关闭后保留查询。|
|rec-engine|recsys.business.delivery-guard 在缓存命中与新排序签发前重验 item.console_live。开放内容写前每个交付实例必须已迁移并开启，停写后继续保留。索引同步缺少证明时显示未核验。|
|rec-engine 与 user-service|recsys.business.versioned-interests 阻断旧 HTTP 和用户服务覆盖写。引擎的 recsys.business.interest-writes 控制新命令。停写时只关闭后者，保持前者与回执查询。|
|隔离预览引擎|需同时启用安全、recsys.business.preview、版本化兴趣及 recsys.debug.decisions.isolation-required。隔离部署禁止普通交付。两套网关只新增精确 POST /api/debug/preview，4096 字节上限。临时关闭预览时不得回退到推荐或 Feed。|

回退时先关闭两类服务端写，再撤前端写入口。保留原号和回查，确认线上服务均已应用停写。必要时回退展示构建，不撤权限检查、下架门禁或数据库记录。已写入的行按当前版本另行授权修订。重新开放前应验证真实投影、删除传播、搜索索引及跨实例失效和旧调用方。

## C、D 与 F 的共同输入

使用 `recsys-console/src/test/resources/business-{seed,batches}.sql`，按 seed、V001、batches 顺序装入空的独占测试库。sample-v1 覆盖 [2026-12-25,2027-01-01) UTC。用户 23 在夹具中未获授权，25 行只返回 24 行。17 个推荐请求、0 个搜索请求、4 次合格曝光、1 次有效点击、1 次重复点击、1 次转化。CTR 为 25%，CVR 为 100%。归因和成熟资格由投影方核准，使用同日有效标识去重。该冻结口径不作为正式归因或资金依据。interest-v1 是 F 可复用的无写预览，输入只含用户、基线版本和草稿类目。

|协议|约束|
|---|---|
|GET /api/console/access|当前 scope、版本、模块、导入权限和内容写能力。执行时重新判权。|
|GET /api/console/analytics/overview|date、scene 和可选 batch。输出 batch、asOf、coverage 和每日指标。只接收正式统计口径的批准快照，无来源时不得拿旧花费填广告收入。|
|POST /api/console/events/search|filter 可含 date、scene、type、request、userId、itemId、status、batch、from、to。事件行含 id、time、对象、场景、请求、类型、状态及可选 exposure、click、recall。只有明确有效的事实参与指标。|
|POST /api/console/audit/search|filter 可含 actor、resourceId、action、id、date、from、to。外域 AUDIT 批次按 domain 与 id 去重，字段白名单为 actor、action、resourceId、before、version、state、time、domain、id。禁止提交载荷与私密原文。|
|GET /api/console/catalog/items 及 /{id}，POST /api/console/users/search，GET /api/console/users/{id}/history|物料、画像和关联对象只读。新 ID、版本均为文本。|
|POST /api/console/catalog/import-checks|只收 ref。IMPORT 为 1 至 100 行的新增输入，每行仅有十进制文本 id、title、category。固定 insert-v1，目标必须不存在。approved-01 为两行，invalid 验证逐行拒绝。|
|PUT 或 GET /api/console/catalog/commands/{uuid}|提交 resourceId、action、expectedVersion。RUN、RESUME、CANCEL 传预检 digest 和检查点版本。PUBLISH、WITHDRAW 传物料版本。集合 GET 返回本人最近 20 条。|
|GET /api/user/{id}/interest-commands，PUT 或 GET 其下 /{uuid}|快照读取 userId、version、categories。写入 INTERESTS、resourceId、expectedVersion、categories。/recent 提供本人近期摘要。409 保留草稿。|
|POST /api/debug/preview|userId、expectedVersion、categories。返回 userId、version、batch、before、after。只对批准样本做类目优先稳定排序，不代表真实线上模型收益。|

## 复验

在已安装 console 依赖、Chromium、JDK 21、Maven 和 Docker 的独占工作目录执行 `bash scripts/test-console-business.sh -o`。脚本输出证据目录。MockMvc 装配真实控制器、Mapper 和一次性 PostgreSQL，浏览器经本机动态端口访问。身份与授权使用夹具，系统探针未连接共享环境。独立执行 `python3 scripts/check_local_authz.py --suite console` 验证真实 SDK、权限服务和 SpiceDB。A 的真实登录与行为流程通过 `python3 scripts/test-authorized-flow.py --offline` 核对。两类测试证据分别使用，不能推断目标部署已开放。

### 隔离实测证据

本地证据根目录为 `~/Downloads/recsys-B-e29f`，包含原始失败和复验记录。源代码至 `6a195bd2`。复验可从 B 交付提交启动，使用 JDK 21、Docker 和独占 PostgreSQL，不能把测试配置直接用于共享环境。

- `acceptance` 与 `final-browser/shots` 覆盖六个宽度的 54 个页面状态和冲突、继续导入两张额外截图。断言原行焦点、可见性、查询条件、续办位置、上下架和审计。预览请求未经过在线交付。界面用例覆盖页面刷新，服务端用独立作业对象重读检查点，未模拟内容写入中途杀库。
- `diagnostic-final` 两项通过。真实引擎以签名身份请求，授权引擎由夹具替代。先用对照写验证探针，拒绝普通角色和缺少 diagnose 的管理员，允许获权后预览。比较数据库写序列、Redis 指令、键、归因、账户和指标，且不得调用在线曝光、实验和交付。网关两份 YAML 的路径归属与过滤器另测，未启动真实服务发现集群。
- `ui-*` 与 `check:tokens` 记录前端检查。388 项单测、默认 76 项、扩展 46 项、决策 4 项、个人端 8 项、14 项性能检查通过。默认跳过的两项使用独立冻结构建通过。严匹配返回地址曾导致广告主流程无法回到原列表，分离路由归属与精确焦点条件后重验通过。
- `auth`、`authz` 为隔离登录链和对象授权实测。自然曝光 5 项、混排 5 项、沙箱曝光 4 项通过。点击转化与只读对账分别在进程内和 gRPC 各通过 5 项和 4 项。均使用临时验收宿主，未开启真实采集、投放或资金业务。
- Maven 分段复验，根构建最初在引擎使用了更新前的内容依赖，重建隔离 Maven 仓库后继续。预览未限定 JSON 导致响应解析失败，修正后 BusinessBoundaryTest 两项通过。其余模块按依赖分段运行 clean verify 或 clean install。目录测试遇 Kafka 重启后结果未知，引擎 gRPC 回退并发用例遇反射访问异常，未改动相关实现或断言，分别复跑整类 13 项和 4 项通过。保留这两处间歇性风险。最终 tests.tsv 汇总 Surefire 和 Failsafe 共 408 份、2272 项，2252 项通过，零失败与错误。20 项条件跳过含上述 5 个独立浏览器宿主、CI 自检 1 项、外部模型 3 项、外部数据和路径等离线演练 11 项。诊断 IT 两项另计。
- 契约、持久化边界、错误码和运行配置通过。check_onnx_selfcontained.sh 没有发现随包模型，按脚本跳过。首次单独核验时排序报告早于引擎重建，重跑排序后 bundle-check 的引擎 JAR 夹具推理通过。
