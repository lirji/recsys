# 控制台 A 阶段交接

2027-01-01，基线 `8c07dcc2`。本阶段只涉及 #29–#32、#16、#23 和 E08 的安全、恢复部分。原工作区保留。没有修改共享授权、签发关系、启用业务采集或发布生产配置。

## B 阶段权限矩阵

所有“允许”都要通过登录、部署隔离、网关、服务和对应领域的对象校验。菜单与动作按钮只用于提示。管理面按单组织部署，两个组织的同号资源必须分开部署并使用独立 scope。授权服务不可用时不得降级放行。

|入口和合法调用方|角色和服务端判定|受限时的表现|
|---|---|---|
|首页、运维、告警、诊断、物料目录|管理入口要求 ADMIN，领域既有授权继续生效|匿名拒绝，普通用户没有调试入口|
|用户 360、兴趣|ADMIN 加 console_user 的 view，保存另需 edit_interests|写权限查询失败时禁止保存。读失败不把空值当真实数据|
|推荐、搜索、Query、策略覆盖|ADMIN 加对应用户的 diagnose、override 或 deliver。正常交付探针使用签名身份和指定样本的 deliver|explain 与覆盖走引擎 preview 路径。不得用普通交付接口替代预览|
|Feed、搜索广告|ADMIN 加 deliver 或 auction|手动执行。Feed 会影响频控，候选不构成可计费凭证|
|旧自然行为、批量协议|前者要求 ADMIN、对象 report，整批先核权。专用 v2 仍要求 BEHAVIOR_REPORT 和原协议|浏览器缺交付标识或授权时不回传。旧广告回传全部拒绝|
|离线报表|ADMIN 加对应 report 文件的 view，目录逐文件过滤，读取重验|文件名不得绕过授权，账户报表另走广告主接口|
|广告主、广告、账户报表、审核|ADVERTISER 或 ADMIN 进入。目录使用强制关系判权，view、edit、manage、review、administrate 分开|无权账户不能查询，开户清单只查本人，非本人原号不可探测|
|实验|ADMIN 加 experiment/current 的 view，执行另验具体动作和版本|旧 Redis 直写拒绝，停写仍能查历史|
|个人空间|开放时按 OIDC 本人身份和同意状态校验|无入口时显示暂无可用功能。不得代入调试身份|

原公开 GET 包含 alerts、diagnosis、items 及详情、user 详情、report/index、report/file、system 下的 overview、modules、health、metrics、apis、commands、ops。现在这些路径归入管理面。旧引擎推荐、搜索、Feed、Query、搜索广告、兴趣和实验不再从 permit-paths 继承匿名读取。保留认证、个人、合作方、批量和基础设施各自的协议边界。静态路由和限流配置沿用原转发，不承担授权。探针和本地排序演练已迁移，外部调用方与目标环境覆盖配置需要在启用前逐一核验。

目标部署需独立内部密钥、集成范围和可用的权限服务。对象编码使用 ResourceAccess.objectId；console_user 授权定义见隔离夹具 console-resources.zed。禁止将测试授权直接发布到共享环境。默认不开新写。

## 状态与数据契约

- 当前文档内按会话代、调试对象、页面及请求批次保存历史。推荐连续两次，进入第二条观测再返回，应仍有两条且仅发两次请求。返回恢复展开与焦点。兴趣草稿按对象隔离，刷新不恢复。换身份、组织或授权失效时清缓存，迟到结果按旧会话代丢弃。
- 401 仅保留白名单站内地址、允许的筛选和安全锚点。过滤令牌、原始搜索词、游标和重复参数。重新登录比对原身份，换主体回角色首页。登录、回调不进循环。403、未知地址、未开放、对象不可用分别显示，地址和页面标题不得透露对象。
- 标识优先采用十进制文本。旧数字超出安全整数范围时禁止反推、关联和写入。主体不符整批拒绝。缺阶段数据仅展示最终结果，缺分母显示无样本，缺值显示未知，真实 0 保留。读取时间不能冒充数据截止时间。旧广告事件的花费为估计值，不作结算依据。
- 实验和目录通过 GET /api/experiment/commands、/api/advertiser/{id}/catalog-commands、/api/advertiser/catalog-commands 查本人记录。支持 state、from、to、limit、cursor。游标绑定主体、范围和筛选。时间截点固定，状态以本次读取为准。只展示摘要，选原号后另查单号。实验事务完成前无可见记录，查无结果不能断言失败，也不自动换号重做。

## 停写与回退

1. 网关与所有广告主节点关闭 AD_CATALOG_ADMISSION。保留 AD_CATALOG_STRICT_HEADERS、AD_CATALOG_RELIABLE 和恢复实例。实验只在获授权的目标范围关闭 experiment_head.writable 与引擎 RECSYS_EXPERIMENT_VERSIONS_COMMANDS，网关和引擎保留 RECSYS_EXPERIMENT_VERSIONS_ENABLED。
2. 前端移除 catalog-writes、experiment-commands，保留 catalog-commands、experiment-versions。重新检查构建与服务配置。清空开关不得恢复旧直写。
3. 验证新号未受理、原号仍可查、旧写被拒，按原号核对业务效果和账本后再考虑恢复。禁止通过删除记录、切旧端点或自动重放回退。界面异常时保留后端授权与停写，先回退对应展示变更。

## 验收证据

本机独立证据目录为 ~/Downloads/recsys-A-8c07，包含隔离测试日志和六档截图。原始日志留在本机，不纳入仓库。A1 反例见 basepw、baseunit。A2–A5 截图位于各自的 a2shots、a3shots、a4shots、a5shots。浏览器拦截样例只证明交互和请求次数。真实服务结果另计。

|编号|隔离证据和结果|
|---|---|
|#29|targeted 的 19 项网关与 1 项方法代理测试通过。真实 SDK、权限服务和 SpiceDB 的 console-resources、full、root-recovery、status-fanout 均通过。双组织同号隔离和撤权故障恢复分别见 identity、revokeresult。首次撤权矩阵一项应为 403 却收到 503，未发生越权写入。独立复跑全部匹配。|
|#30|return/def 验证历史 2 条、请求 2 次、返回焦点、按人隔离草稿、换账号无旧数据、同主体恢复筛选。首次换账号重登只更新 URL，调整路由挂载位置后复验进入新首页。|
|#31|同一批 Feed 中的 9007199254740993 精确展示，错用户整批拒绝。用例覆盖无分母、缺阶段数据和历史报表过期。默认构建不向旧广告接口发写入。|
|#32|return/shots 和 recommend、search-ads、experiment 各含 390、767、768、991、992、1440 六档截图。inspected 记录页面宽度等于视口宽度，推荐两次，无自动检索或写入。|
|#16、#23、E08|实验版本库 8 项、双库目录 8 项通过。目录首次独立开户演练未命中丢响应位置，先验证授权清单就绪再注入，原号找回及跨主体拒绝通过。账本只读验证见 sandbox-reconciliation。回退验证使用隔离配置、真实数据库及浏览器样例，未改动目标环境。|

前端最终批次见 return/results。令牌检查、lint、类型、381 项单测、默认和冻结构建通过。浏览器默认 76、扩展 46、决策 4、个人 8、冻结 2，合计 136 项。默认构建跳过的两项仅在冻结构建执行。脚本预算与交互 14 项通过。八项 ONNX 自包含、契约、持久化、错误目录与运行配置检查见 checks。

真实隔离回归补充结果如下。

- authorized-final 使用原始离线验收脚本，覆盖 Casdoor、PKCE、签名请求、自然及图文搜索、可见与点击、撤权、重复事件、PostgreSQL、Kafka 和 Seen 重启恢复。两次在发现文档之后中断，诊断复跑和恢复原脚本后的复跑均通过。未锁定间歇中断的根因。
- natural-exposure、feed-exposure、sandbox-reconciliation 分别核验独立协议。点击转化首次 gRPC 浏览器超时，复跑见 click2，进程内和 gRPC 各 5 项，检查账本、Outbox 及最终资金对账。所有写入仅限隔离种子。
- 发布脚本、排序就绪与 batch2 脚本回归通过。完整构建在修改前已启动，旧平台类没有新增方法，因此最终验收使用 db5e686a 的冻结源码重新 clean verify。
