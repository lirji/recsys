# 控制台 D · 广告审核、隔离运营与账务

## 基线及决策

基线为 A `e29fa7f6`、B `3351195a`。核验 A 的 realresults、revokeresult 和 B 的 acceptance、test:run.final。B 的事件快照和操作审计没有财务签收，不能按事件数、报价、预估花费推算收入。D 的目录原号查询、授权日志、模拟运行和隔离财务记录各按自己的受权入口核对。没有向 B 事件快照写入隔离事实。

沿用已批准的范围和单条审核。先固定过期版本反例，再补服务端授权、版本和幂等，接入现有详情和命令回查，最后做隔离运营与报表联验。采用服务端跨分片授权过滤，避免浏览器逐户扫描。新增日账是有界且只读的独立批次，历史 ad_event 只有广告标识、事件时间和估算值，无法证明账户归属、币种及冲正。

## 接入与回退

|项目|隔离启用条件与路径|停用及保留|
|---|---|---|
|#08|强制授权、绑定组织、可靠目录和严格命令头就绪后，服务端 AD_CATALOG_REVIEWS=true，前端 VITE_CONSOLE_FEATURES 添加 ad-reviews。catalog-commands 保留查询，catalog-writes 才开放提交。/ad-reviews → /advertiser/ad/:adId → 原队列|网关和全部实例先关闭 AD_CATALOG_ADMISSION。保持 AD_CATALOG_RELIABLE、AD_CATALOG_STRICT_HEADERS 及恢复实例。移除 catalog-writes，保留命令查询，最后再关闭审核入口。禁止恢复旧直写。|
|#25、#01|仅在独占 ds_0 使用 db/ad-report/V001__isolated_daily.sql。明确绑定 recsys.integration.scope，已有 recsys.ad.pilot.admin、finance 和新增 daily 同时开启，配置 recsys.ad.pilot.daily-batch。前端需要 daily-reports、pilot-finance。/dashboard 输入账户 → /advertiser/:id/report?budgetDate=日期 → 同户明细|关闭 daily，移除 daily-reports，保留授权回查和原批次。日账与沙箱余额不可相加。|
|#16|启用日账的 /search-ads 使用手动候选入口。不开启任何曝光、点击或转化采集开关。按凭证和订单核对，按账户进入报表和获权模拟|撤掉入口前确认独立 Sandbox 各采集开关仍关闭。|
|E05–07|/advertiser/:id 下 campaigns、groups、simulation、conversions、finance 复用 operation-access、ISOLATED 和原 pilot-* 开关。仅由隔离种子及测试角色执行|先停新命令，保留运行号、交易号、已受理操作及财务查询。不得重发、补扣或删除既有事实。|

### 读取和命令

- GET /api/advertiser/review-queue 按 owner、ad、status、from、to、cursor 过滤。时间为目录更新时间，左闭右开。审核动作与 view 交集先于分页，十条一批，按广告编号升序。只读已物化版本，详情按最新五次已完成审核显示历史。前端不承诺固定总数。
- POST /api/advertiser/ad/{adId}/review 保留两个目录命令头，decision 为 approve 或 reject，reason 最长 500 字符。expectedVersion 使用正整数十进制字符串。旧完成命令可查询。预留阶段拒绝冲突并解除占用，最终阶段在同一分片事务锁定版本、更新待审行、写事件和物化版本。版本或状态不符不发布成功事件。超时先 GET /api/advertiser/{owner}/catalog-commands/{id}，换人不能代查本人命令。
- GET /api/advertiser/{owner}/daily-report 按 start、end 和可选 ad 查询。UTC 日期闭区间最多 31 天、1000 行。角色须有账户 view 与 finance_read。下载另要求 daily-exporters 中的主体摘要和相同 download 批次，默认无人可导出。每次下载重新读取原范围并复核权限，前端核对批次与全量字段后生成 CSV。缺记录不能视作零，未决不计入已入账。
- 只对已由隔离核对方确认、以分为精确单位的 CNY 样本使用 isolated_ad_day。应用只授 SELECT，每批一次追加，禁止覆盖、跨组织复制和混入真实数据。不得将微元数据舍入后当成已核对的分。尚无正式接入、生产账期、跨场景分摊或真实收入签收。Q6 待财务确认，#01 继续显示账本未接入。

### 验证与恢复位置

本地隔离证据根为 `~/Downloads/recsys-D-3351`。首次失败见 red，过期审核原先收到 200。green、green2 记录修复过程，分片中间件拒绝多表更新，改为同一事务先锁聚合版本再条件更新。green3 的目录并发组通过，另有测试宿主超时，需以独立复验为准。脚本 checks、浏览器 ui6 记录退出值。浏览器拦截样本只证明交互，独立数据库和 SDK 验证另列。禁止把隔离结果当作真实投放、资金和生产验收。

### 交付与复验记录（2027-01-01，独占工作树）

后端与网关 `fa50eda5`，控制台与浏览器用例 `ccc103ee`。B 基线的 CI 与 console-ci 成功。D 独立分支 push 不触发这两条工作流，未将 B 的检查计作 D 结果。

|范围|复核依据|结论或边界|
|---|---|---|
|#08|red、race6、auth6、http6、ext6、def6|广告 102 在版本 2 换创意后旧确认拒绝。两个主体同时处理版本 3，一次 200、一次 409，最终版本 4。失去响应后停止新审核，同号同参可取结果，换版本冲突。撤下入口后旧书签无队列请求，详情旧写保持禁用。无数据、503、403 清空上批。|
|#16|ext6、def6|仅手动检索。样例资格 8c1465f8-0d8c-4f65-8681-60771cd84926 的可见回执可读，报价 2.000000 元，实收未确认。缺资格不发请求。正式投放和采集保持关闭。|
|#25、#01|target4、ext6、latest/d-daily-*|浏览器 D1 批，2026-12-31 UTC，同一隔离账户、CNY、两条明细，124 分和 −1 分合计 123 分，未决 7 + 7 = 14 分。导出前撤权无文件。驾驶舱不按场景分拆隔离账，正式广告收入不可用。数据库样例独立验证过滤和导出权限，并非同一笔端到端流水。|
|E05|target4、ext6|5 项计划及隔离日账测试通过。无组限额时沿用计划，未分组不冒认父级。浏览器显示计划 11、组 21、继承 200.000000 CNY。|
|E06|sim6、target4、target5、ext6|独立离线进程样例与模拟目录测试分次通过。取消和终态按原运行号核对，区间与局限单列。零增量探针只覆盖测试库，不证明生产流量状态。|
|E07|green、ext6|转化 4、财务命令 9、对账 11 项通过。浏览器验证审批分权、丢响应按原号、404 不补写、撤权清空。|

前端令牌、lint、typecheck、默认构建、性能 14 项通过。test:run.6 在宿主高负载下 384/388，4 项原限时超时，retry2 以单进程复跑三个文件 13/13 通过。默认 77 项、扩展 51 项、策略 4 项、个人 8 项、冻结排序 2 项（frozen-6b）通过。默认、扩展构建分别使用独立回环端口 15473 和 15479，冻结构建单独输出，未放宽浏览器超时或断言。latest 下 d-* 与 pilot-* 九组截图各含 390、767、768、991、992、1440。ONNX、自包含契约、持久化、错误码及运行配置检查见 checks。

E/F 复用前须区分目录命令、试点交易、资格、独立转化事件、日账批次，不能跨类型拼号或从广告号推断资格。导出仅用于批准的隔离主体。正式收入、跨场景归因、生产币种、账期和财务签收待 Q6，缺任何依据都保持不可用。

### 真实隔离接口及失败记录

- 广告控制器走独占 PostgreSQL、Redis、Kafka，http6 通过子资源、提审、驳回、再次提交、删除传播故障和原号恢复。race6 的目录业务 9/9，target4 的计划与日报 5/5、广告仓储 10/10、模拟目录 3/3。target4、target5 的整组退出值为失败，首次建库、Kafka 建主题和目录 503 的结果都保留。
- auth6 与 authorization-summary.json 记录完整权限场景。使用项目固定版本的 auth-platform、SDK、独占 SpiceDB 与服务 HTTP。账户 1 成员无平台审核权、审核人无账户 2 读取权时均拒绝。原号读取、完成历史及开户权限回执丢失通过。
- 模拟隔离测试修正见 `d17b32f4`。初次同库创建 ad_event 探针触发防混库规则。sim6 在模拟前后检查无投放表，账务、行为和实验三张空表与其序列均无增量，重复消费无第二个结果。再新建同名空表验证 403。target5 离线回放 4/4、离线 PostgreSQL 3/3。
- sandbox-reconciliation3 与 click-conversion-ui3 在独占宿主分别验证进程内和 gRPC 两种路径，分别 4+4 和 5+5。首次宿主启动超时，复验在临时副本将启动等候上限从 240 秒调至 600 秒，回环端口改为 15486–15488，无业务或浏览器断言变化。只读对账前后资金表无变化，点击及转化使用一次性测试账本。natural-exposure2 通过 5 项，核对 PostgreSQL 唯一事实和待发记录，未投递 Kafka。
- 全量 verify 首次阻塞在镜像枚举，中止后用 Testcontainers 的 -DuseFilter=true 从 clean 开始重跑。verify2 的网关 48/48，至第 10/24 模块 recsys-recall 停止，RealtimeProjectionRedisTest.java:72 在初读热榜时取空列表首项，recallRetry 单独运行再次复现。该模块与 B 相同，没有调整 40ms 等待预算。未完成的模块、条件跳过和目标环境均不算通过。仅交付任务分支，不合并、不部署。
- feed3 在独占回环 15485 通过混排 5 项，覆盖丢回执、身份切换和隐藏页零采集。默认端口 4185 被占用，未复用或停止占用者。两项曝光专项未执行 Kafka 投递。
- 登录验收 oidc3 的发现请求返回 200，但在导航后读取响应体失败。`8c059dbf` 让浏览器收到发现文档即读取，保留发行方、PKCE、回调与撤权校验。oidc4 和原脚本复验 oidc5 的独占身份服务、签名网关、服务端重试、撤权、重复消息和重启通过。该链验证个人身份，不代表生产广告授权。
