# 后续改造实施与验收

2026-12-29 · [清单](FOLLOW_UP_PLAN.md) · [设计](FOLLOW_UP_DESIGN.md) · 基线 `bc44e24e`

本次以本机演示栈、独占实例与合成数据为范围。共享环境、真实采集、增量竞价和生产切换保持关闭。下文分别列实现、验收条件和缺失证据。

## R1、R2 部署与开关

- [本机启动](../../../scripts/dev-local.sh)固定项目 recsys，通过 [预检](../../../scripts/check-runtime-config.py) 比对相邻 dev-infra、现有 PG 数据卷和系统标识、回环映射、镜像、JVM、环境和注册集合。使用 `bash scripts/dev-local.sh check preflight` 预览，使用 `bash scripts/dev-local.sh check live` 检查实际注册与只读路由。启动失败时保留原库，核对首次差异、数据卷和上一组镜像。禁止改名另起数据库或删卷重置。
- 使用[本机参数](../../../scripts/dev-local.env.example)与相邻 dev-infra，中央端口加载器覆盖本机 UI 端口。敏感变量从本机受控环境传入。用 RECSYS_COMPOSE_OVERRIDE 指定镜像固定版本。干净导出 `50d53a36` 连续两次执行 `up --no-build --no-recreate` 后各自执行 live，9 个容器 ID 和镜像完全相同，Nacos 与网关均确认 8 个应用。这里验证已有栈复用，非空机器全新安装。错误卷在启动前被拒绝。负载高时观察到健康集合不完整，单次探针不可作为接流依据。
- [Compose](../../../docker/docker-compose.yml) 传递 4 个 Vite 参数及各宿主开关。前端键只在构建时生效。后端以 application.yml、活动 profile、optional Nacos 导入与实例环境为输入，需验证实际路由。默认命名空间 DEFAULT_GROUP 的网关、控制台、引擎与广告主四个同名 yml 均返回 404，不能据此推断其他环境。读写依赖、关闭态、作用域冲突、采样率与端口、评分宿主、可选裸环境键共 9 项本机测试通过。RuntimeBindingTest 使用独立 Spring Environment 核对系统环境、导入值和命令行参数优先级，覆盖直接占位符、Binder 及整数绑定错误。该测试未更改共享 Nacos。
- 同一前端源在 Vite 生产构建下分别启用空集合、合成只读集合 `traces,series,incidents,experiment-versions,catalog-pages,experience-read`。Chromium 经真实演示网关，默认版无历史和事件入口，第二版两项均出现。未授权事件请求 401，回到登录页，两版均 0 次体验发送。该试验不构成 OIDC 读权限验证。

## R3、R4、R5 召回和浏览器

[召回与缓存实测](RECALL_WINDOWS.md)保留首次失败和不同来源的分母。默认 TTL 仍为 300 秒。DB 和固定候选副本的有效点击与重复点击，在可见后立即、中段、过期前均为 2/2 仍返回目标，到期后 0/2。样本为受控对照，不能外推全站比例。负载期间真实请求出现冷召回空集，不能据单次有结果判定容量通过。

[本机浏览器脚本](../../../scripts/test-runtime-flow.py) 使用 `python3 scripts/test-runtime-flow.py --local-demo`，只适用于有合成数据写权限的本机演示栈。会留下随机测试用户的行为行。浏览器经同源网关两次各取 3 条，6 个不同曝光，两次提交同一点击后 PostgreSQL 仅一条点击，6 条曝光与 Redis 的用户、物品及分桶一致。浏览器无 API 拦截。该栈使用旧行为模式，可靠投递与 Seen 消费用独占测试另验，不能宣称这个点击穿透了可靠链路。

## B1 至 B5

基线专项 64 项覆盖 PostgreSQL、HTTP、版本权威、报告发布、观测、体验与广告目录。网关 16 项覆盖兼容读、身份传播与协议。17 个接口的提案校验覆盖 19 份正文、两组回查、4 个反例。生产契约仍以[接口清单](../console-renewal/INTERFACES.md)为准。

### B1 资源与真实身份边界

本机相邻 auth-platform 的 recsys.zed 原有 user、group、platform、advertiser 四类定义。原约定的冒号及带点的资源名在独占 SpiceDB v1.56.2 下写关系触发 object_id 校验失败。现由 [ResourceAccess.objectId](../../../recsys-platform/src/main/java/com/recsys/platform/security/ResourceAccess.java) 编成 `v1/<scope>/<原标识 UTF-8 的无填充 Base64URL>`。示例为 `v1/pilot/Y3VycmVudA`。业务接口、数据库原始主键、广告主数字 ID 均保持原样。不能尝试第二种 ID 回退授权。老授权如存在，需负责人核对来源、范围及新旧映射再切换，回退先关入口。

[七类资源测试定义](../../../recsys-advertiser/src/test/resources/console-resources.zed) 只拼接到一次性容器。复用 [真实授权测试](../../../scripts/test-catalog-authz.py) 的 --scenario console-resources，使用核定的 auth-platform-server JAR、recsys.zed、authzed/spicedb:v1.56.2。16 个动作逐一核对单独授予、另一主体、另一范围、同资源其他动作与撤权后强一致读。修正后平台、HTTP 与目录专项 8 项通过。目录 full、root-recovery、status-fanout 三个独占场景通过。首次故障注入只观测到 SDK 返回 503，立即断言时上游成功信号尚未出现。测试改用 5 秒有界锁存器，只有代理实际收到关系写入 200 后才记录丢响应，SDK 时限不变。真实 Casdoor 预设端口 8000 与持续运行的权限服务 8210 未连通。未修改共享 schema、组织、凭据或关系。跨组织登录、过期、组映射及真实审计尚待授权环境。

### B2 观测

本机 Grafana /api/health 数据库状态 ok，Prometheus 查询 recsys 目标 up 合计 8，Tempo 查询返回 3 条样本。未把测试追踪登记为可信资源。缺少经核准的追踪归属、发布、SLO、值班及日志投影，不能开放真实查询和处置。故障与越权在独占库按[观测手册](../../../recsys-console/src/main/resources/db/observation/README.md)验证。

### B3、B4 目录、实验与写入

隔离验证版本、名单断点、报表冻结、事件和目录命令。主库没有可靠目录 control 和实验指针，未在有流量实例上引导、切换双片写权限或启用命令。真实部署沿用[目录手册](../console-renewal/CATALOG.md)与[实验手册](../console-renewal/EXPERIMENT.md)，逐域停止、按原号查回执。验证身份不明或关系来源不可信时保持关闭。

独立沙箱的自然曝光 5 项、广告曝光 4 项、只读对账两种模式各 4 项通过。自然验证到 PostgreSQL 和原子 Outbox，广告验证到原账本与 Kafka 投影。首次混排与权限编译共用 target 发生冲突，分目录后 4/5 通过，历史对比用例超时，页面保留原号。点击转化 in-process 5/5，grpc 首次 4/5，首次交付等待响应超时。保留失败，独立复验使用原始时限。

混排第二次运行通过前四项，最后清理独占 Chromium 时超时。结束并行构建后完整串行跑混排 5/5、grpc 点击转化 5/5，资金宿主的核对通过。五个浏览器脚本覆盖的独占测试合计 32 项，计数取各模式一次完整通过的结果。自然和混排脚本没有验证 Kafka 投递。

### B5 政策

本机主库已按[安装说明](../../../recsys-console/src/main/resources/db/experience/README.md)执行单项 V001，核对原卷和系统标识后提交，未写审批。审批与运行角色均为 NOLOGIN。回滚事务内合成政策验证运行角色不能改审批状态，但能锁行、写分钟桶、清理到期及撤销数据。回滚后两表均 0 行。再次安装因同名角色而拒绝，复查两表仍为空，运行角色有 lock_epoch 更新权、无 state 更新权。本机演示应用仍使用超级用户连接，不具备真实采集的最小权限条件。还需分离实际连接、独立批准用途、构建、额度和留存期，复核备份复删，再考虑开通。当前未获批准，浏览器采样为 0。

## ER-S22 至 S25

- [S22、S23 样本和训练](CVR_RESULT.md) 在隔离数据上核对冻结、时间切分、制品和运行时。另在本机 recsys 与 recsys_ds1 两个数据库分别执行 [只读核对](../../../scripts/check-cvr-shard.sql)，两侧 ad 和 ad_creative 的审核列均符合建表契约。无真实样本或正式模型部署。
- [S24、S25 实验与恢复](S24_S25_RESULT.md) 使用合成数据验证排序、分母、恢复与对账。仅本地演练。缺少获批目标、真实恢复实例、旧新客户端及跨日未结义务清单，不批准真实切换。


## 集成和本机部署

- JDK 21、24 个模块打包成功。15 个关键类集成测试共 92 项，90 项通过，RankEvidenceTest、DfmCvrServiceTest 各一个外部制品用例在该轮跳过，在有模型的专项运行中通过。冷目录预读另验空结果不重试和超时取消 2 项。另有独占和同机并行构建各 10 轮，共 120 项时限测试通过，保留原 20/80/250 ms 约束。
- 复验 10 个 ONNX 单文件、10 个编码样例、持久化边界、历史 SQL、公开错误与生成物。恢复矩阵最终批次 88 项通过，分批去重 156 项。隔离环境冻结后恢复主表与核对耗时 1.113 秒，完成投影和对账共 7.016 秒。这些数值不能作为生产承诺。
- 8 个 Java 镜像从干净导出构建，7 个服务运行 `6ab3a9d1`，引擎单独更新到 `5ced4e9e`。前端目录相对 `5ca598e6` 无变化，沿用其镜像。保留原命名卷、数据、回环端口与上版镜像。服务级回退使用上版固定镜像并重新检查注册，不能撤销政策记录或重置库。
- Docker inspect 返回的可选变量可能是无等号裸键，旧探针解析失败，已区分未设置与显式空值。分片服务首次 DataSource 健康检查较慢，待 8 个应用和 Nacos 全部就绪后执行真实浏览器验证。
- 应用重建后第一次未预读请求得到空集，后续冷用户正常。引擎增加可选的单次目录预读，本机两次独立重建首访均返回 3 项。五分钟容量测试受压两轮分别 592/600、599/600 满额；去掉并发构建及其他演练后 600/600 满额，P95 25.999 ms、P99 77.329 ms。测试环境的独占结果不覆盖受压失败，见[各路证据](RECALL_WINDOWS.md)。
