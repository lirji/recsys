# B1–B5 后端实施与联调状态

2026-12-29 · 基线 `e8c74014` · 17 个操作已有服务端实现。未修改生产配置、部署服务、导入线上关系或开启真实采样。

[接口清单](INTERFACES.md) · [OpenAPI](PROPOSED.openapi.yaml) · [原方案](BACKEND_PLAN.md) · [权限、事务和故障恢复设计](BACKEND_DESIGN.md)

## 当前可联调的范围

|批次|代码和本地验证范围|放量前仍需核对|
|---|---|---|
|B1|网关与服务端共用[旧 GET 清单](../../../recsys-platform/src/main/java/com/recsys/platform/security/ConsoleRoutes.java)，仅保留 14 项。其他控制台入口要求管理员及资源授权|检查生效的 Nacos 配置、内部网络、真实 Casdoor 组织与角色、跨组织拒绝、撤权和授权服务故障|
|B2|I1 调用树、I2 时序、I4 事件列表、详情、日志、命令查询共 6 个 GET。[观测迁移、投影与开关](../../../recsys-console/src/main/resources/db/observation/README.md)|接入可信追踪归属、真实 Tempo、Prometheus、发布和 SLO 记录、脱敏日志与值班投影。Grafana 外链单独核实权限|
|B3|I5 能力和分页 3 个 GET，I6 当前与历史版本、原号查询及报表绑定 4 个 GET。[目录手册](CATALOG.md) · [实验手册](EXPERIMENT.md)|验证双分片、权限列表完整性、注册节点与实际接流集合一致，核对 A/B 统计窗口与历史文件摘要|
|B4|I4 事件动作、I6 实验命令各 1 个 POST，另对原有 14 种目录写在两层校验命令头。各域可独立停写并保留原号查询|逐域演练掉响应、故障恢复、滚动部署和旧节点隔离。目录需验证真实 writer、Kafka 与消费投影|
|B5|I3 批次接收与汇总共 2 个操作，默认停收。用合成数据验证准入、限流、阈值、并发、撤销和过期删除|审批采样率、阈值口径、保留期、删除延迟和备份恢复。仅限单组织试点|

## 接入顺序

1. 网关及服务启用 `RECSYS_SECURITY_ENABLED`，使用按环境隔离、非默认的 `RECSYS_INTERNAL_SECRET`。指定唯一 `recsys.integration.scope`，仅用 1–48 个字母、数字、下划线或连字符。真实环境开启 `RECSYS_EDGE_CASDOOR` 并固定 issuer、JWKS、组织、audience 和组映射。禁止把演示账号与真实用户放入同一授权范围。
2. 配置 SDK 的 `authz.client.server-url`、`authz.client.token`、连接与读取超时。控制台和引擎按当前主体对 `<scope>:<资源标识>` 做强一致判权。广告沿用独立授权域及原有资源编号。权限平台关系、访问凭据和审批记录由环境提供。核实无授权、错误场景、默认密钥和授权引擎不可用均不会写入。
3. 在对应服务主库按模块手册安装版本化 SQL。应用不会在启动时替管理员批准政策或创建业务数据。先装观测和回查，再启分页与版本只读，最后按域逐项开放新命令。版本模式下网关和引擎同时设置 `recsys.experiment.versions.enabled=true`。切换时封写，排空旧实例，再启用新准入。
4. 各域验收后分别构建对应前端键。停止新命令时保留严格检查、状态、回执与恢复链路。实验回滚生成新版本，已发布报表保持冻结。不得以移除命令头或恢复旧写接口作为重试手段。

## I3 审批、停收与保留

在控制台主库安装[体验迁移](../../../recsys-console/src/main/resources/db/experience/V001__experience.sql)。审批角色独占政策变更并在受控系统中留痕。运行角色只需读取政策及 `UPDATE(lock_epoch)` 支持行锁，读写和清理分钟桶。不得授予运行角色整表修改政策的权限。

- 每个范围和构建绑定一个审批版本。外部审批通过后填写批准引用、时间区间、最晚删除时间、保留分钟数、允许清理延迟、抽样率、字节和每分钟样本限额、模板、指标与抑制阈值。模板和指标用英文逗号分隔，不加空格。变更口径换新构建，禁止原地调整已采集构建的定义。
- 先启 `recsys.console.experience.cleanup=true`，默认每 60 秒扫描，单轮最多 10 批，每批 1000 行。检查清理日志和错误告警。逾期超出批准延迟时整个范围停止接收，数据库不可达也拒收。撤销后立即禁止读写，后续扫描删除。最晚到期取接收桶结束加获批时长、首次到期时间和政策删除上限中的最早值。
- `recsys.console.experience.enabled=true` 注册入口。读取还需 `read=true`、政策 `can_read`、`experience` 对应构建的 `view` 权限。每次最多检查 32 个可读构建，汇总最多 500 行。仅返回完整 UTC 分钟内满足 `EVENTS` 门槛的分桶，无法证明不同用户数。
- 传输还需同前缀 `send=true`、政策 `ACTIVE`、对应构建的 `send` 权限和网关正数 `recsys.console.experience.gateway-batches-per-minute`。每批最多 32 KiB 和 20 个样本，网关批次与服务主体限额按单实例执行，构建总量由数据库串行校验。多副本先核对整体限额。接收无幂等键，代理禁止重试和采集正文。
- 前端启用 `experience-send` 时必须核对 `VITE_CONSOLE_BUILD`、`VITE_EXPERIENCE_SAMPLE_RATE`。紧急停收先将政策切换到 `PAUSED`，再关网关和服务端接收、移除前端发送键并重建。需删除时切换 `REVOKED`。清理任务独立保留，备份恢复后复删。若要求按个人删除或按不同人数抑制，保持停收。


## 本地验证证据

- `da733d9d`、`2d7661d3`、`32276397`、`b495c3d2`、`8087a1be`、`84cc7d72` 分别对应授权、观测、体验和网关、目录、实验与报表、控制台 HTTP 回归。对照 Spring 映射与 OpenAPI，17 个方法和路径全部匹配。`check-proposals.py` 验证前端开关、必填参数、19 份正文、两组回查和 4 个反例。静态对照不代表外部服务已验收。
- `ConsoleIntegrationHttpTest` 在回环端口启动实际控制台，以可撤销的授权关系验证 10 条路由注册、匿名拒绝、非边缘场景拒绝、切换主体、撤权和成功入库。`ObservationPostgresTest` 和 `ExperiencePostgresTest` 使用临时数据库、Redis 和本地来源，三类测试共 12 项通过。目录及实验复验入口见各模块手册。
- 使用独立端口的 Chromium、Vite、实际网关、控制台和临时 PostgreSQL，未拦截浏览器请求。仅启用 `vitals,experience-read,experience-send`，演示身份通过本地授权 HTTP 替身判权。报表页离开时提交一次合成批次返回 204，数据库计数增加 2。观测页聚合 GET 返回 200，页面显示预置的上一分钟分桶。清理任务在无登录身份下正常执行。未连接真实身份系统。
- 前端隔离副本通过令牌、lint、类型、构建和 365 项单测。浏览器默认 68 项、扩展 26 项和性能脚本 14 项通过。扩展套件使用隔离响应，真实网关的浏览器验证仅覆盖上述体验场景。
