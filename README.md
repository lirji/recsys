# recsys —— 推荐系统(生产导向脚手架)

基于 Java 21 + Spring Boot 3.2 的推荐系统,Maven 多模块单仓,面向生产标准但可本地一键跑通。

后续建设见 [48 项升级实施方案与详细设计](docs/plans/recsys-upgrade/PLAN.md)。按原编号查找前置依赖、代码落点、接口、页面交互、验收与回退。该方案已批准实施。[本地核验与开关](docs/plans/recsys-upgrade/SERVING.md#local-checks)记录了当前可复现的范围。

持久层采用 MyBatis-Plus + Mapper XML，支持 PostgreSQL/pgvector 与原 ShardingSphere 分片；结构、数据源绑定及新增查询约定见[持久层与 Mapper 规范](docs/13-持久层与Mapper规范.md)。

公开错误统一使用版本化错误目录，页面显示错误码和安全提示；HTTP、gRPC、离线作业及未知结果的处理约定见[错误码与故障处理](docs/14-错误码与故障处理.md)。

本机 Docker 部署后发现的推荐缓存条数和 PostgreSQL 排序规则版本问题，见[修复方案与实施计划](docs/plans/runtime-correctness/PLAN.md)及[后续联调与优化清单](docs/plans/runtime-correctness/FOLLOW_UPS.md)。两项修复已在本机完成，见[部署和验收记录](docs/plans/runtime-correctness/RESULT.md)、[后续改造方案](docs/plans/runtime-correctness/FOLLOW_UP_PLAN.md)、[详细设计](docs/plans/runtime-correctness/FOLLOW_UP_DESIGN.md)和[后续分项验收](docs/plans/runtime-correctness/FOLLOW_UP_RESULT.md)。

> 设计文档见 `docs/`(项目总览 / 技术栈 / 架构设计 / 关键技术点 / 系统能力 / 本地运行 / 权限接入,及 `docs/skills/` 19 篇技术拆解);`PLAN.md` 为初始搭建计划(历史存档),现状以 `docs/00-项目总览.md` 为准。

> 企业级建设（2026-10-15）：[现状优势与风险评估](docs/12-企业级搜推广评估.md)及[下一阶段计划草案](docs/design/enterprise-reliability/PLAN.md)。优先补齐曝光可信、钱算对、事件不漏、故障可恢复、效果可验证；实施状态和逐片验收见[实施清单](docs/design/enterprise-reliability/IMPLEMENTATION_SLICES.md)；当前 sandbox 切片通过不表示整体或生产验收完成。

> 广告后台修复（2026-10-16）：五项修复及本机 Docker 交付已完成，最终提交、CI、镜像与验收记录见 [ADV-UI-01 交付归档](docs/plans/advertiser-console-fixes/RESULT.md)。

> CPC／CPA 前端接入：[ADV-UI-02 执行方案](docs/design/sandbox-click-conversion-ui/PLAN.md)（DONE/PASS，已实现并部署代码；共享环境两项新开关默认关闭，见[交付记录](docs/design/sandbox-click-conversion-ui/RESULT.md)）。复用现有 C11/C12 后端，不恢复暂停的企业可靠性后续切片。

## 环境要求

| 依赖 | 版本 | 说明 |
|---|---|---|
| JDK | 21 | `/usr/libexec/java_home -v 21` |
| Maven | 3.9+ | |
| Docker | + Compose | 提供 postgres/redis 等中间件 |
| Gemini API Key | 可选 | 向量化用;未申请前留空不影响编译与骨架 |

## 模块结构

```
recsys/
├── recsys-common      # 共享契约:接口/DTO/常量(被所有模块依赖,改动需广播)
├── recsys-ad-common   # 广告共享契约(BidType/AdCatalogEvent/sharding.yaml)  [lib]
├── recsys-proto       # gRPC 契约(.proto + 防腐 mapper + 内部令牌拦截器)     [lib]
├── recsys-platform    # 平台安全/Web(内部 HMAC token/过滤器/全局异常)       [lib]
├── recsys-persistence # PG类型处理、MyBatis会话设置与多源装配              [lib]
├── recsys-gateway     # 网关(:8080;边缘认证:自签 JWT 默认/Casdoor OIDC 可选) [app]
├── recsys-rec-engine  # 推荐编排,对外主入口(:8081)            [app]
├── recsys-query       # Query 理解(归一/分词/意图/IDF)          [lib]
├── recsys-recall      # 多路召回(14 通道)                      [lib] Track B
├── recsys-rank        # 排序(规则/ONNX,9 策略)                [lib] Track C
├── recsys-ad          # 搜索广告在线库(召回/竞价/计费/出价)     [lib]
├── recsys-feature     # 特征读写                                [lib] Track C
├── recsys-embedding   # 向量化(Gemini,可降级本地 BGE)         [lib] Track A
├── recsys-content     # 物品元数据                              [lib] Track A
├── recsys-user        # 用户画像                                [lib]
├── recsys-behavior    # 行为采集(:8082)                       [app] Track E
├── recsys-offline     # 离线作业(导入/灌向量/CF/样本/双塔)     [app] Track A/E
│   └── sql/           # 数据库 schema(容器首启自动执行)
├── recsys-console     # 控制台后端 console-api(:8090)          [app] Track F
├── recsys-advertiser      # 广告主管理服务(:8083;可选 auth-platform 判权)  [app]
├── recsys-ad-serving      # 广告投放内部服务(HTTP :8085 / gRPC :9095)    [app]
├── recsys-content-service # 内容内部服务(HTTP :8086 / gRPC :9096)        [app]
├── recsys-user-service    # 用户画像内部服务(HTTP :8087 / gRPC :9097)    [app]
├── recsys-streaming   # 实时特征 Flink 作业(本地 MiniCluster)  [app]
├── libs/authz/        # 供奉依赖:auth-platform SDK jar(未发布制品,根 pom 自动 install-file)
└── console/           # 控制台前端(独立 Vite 工程,nginx 同源托管)  [前端]
```

> 前后端分离:前端为仓库根 `console/`(React SPA,`npm run dev` / nginx),后端 `recsys-console` 只提供控制台 BFF 接口(离线报表读取等)。见 `console/README.md`。

> `[lib]` 为被依赖的计算/领域库(不打可执行 jar);`[app]` 为可执行服务。
> 单体起步:`rec-engine` 聚合各 `[lib]` 在一个进程内跑通;后续可平滑拆为独立微服务。

## 快速开始

```bash
# 1. 准备环境变量
cp .env.example .env        # 按需填写 GEMINI_API_KEY 等

# 2. 启动中间件。数据库/中间件由相邻 dev-infra 管理，脚本负责联动。
scripts/dev-local.sh infra
#   一键全栈容器化(dev-infra 基础设施 + 8 app + 前端,推荐):scripts/dev-local.sh up
#   容器化全部后端服务(网关/编排/behavior/advertiser/console + 内部服务 ad-serving/content/user):
#     docker compose -f docker/docker-compose.yml --profile apps up -d   # 参数化 docker/Dockerfile 构建 fat jar,经 Nacos 互联
#     (Nacos 由 dev-infra 提供,各服务 NACOS_DISCOVERY=true 注册;纯本地 mvn 无 Nacos 时
#      给网关加 --spring.profiles.active=static 回退静态路由)
#   观测栈:scripts/dev-local.sh obs
#   细粒度判权(可选):scripts/dev-local.sh authz
#     起 recsys 专属 SpiceDB(:58544),配合 advertiser 的 RECSYS_AUTHZ_MODE=shadow|enforce,见 docs/09

# 3. 设置 JDK 21 并构建
export JAVA_HOME=$(/usr/libexec/java_home -v 21)
mvn clean install

# 4. (开发阶段)按需启动各服务,例如编排服务:
mvn -pl recsys-rec-engine spring-boot:run
```

## 端口一览

| 服务 | HTTP 端口 | gRPC 端口 | 说明 |
|---|---|---|---|
| gateway | 8080 | - | 统一 API 网关(Docker 默认 Casdoor OIDC 租户登录；可成对切回 legacy 演示模式，docs/09) |
| rec-engine | 8081 | - | 推荐编排,对外主入口 |
| behavior | 8082 | - | 行为采集 |
| advertiser | 8083 | - | 广告主管理(写侧) |
| ad-serving | 8085 | 9095 | 广告投放内部服务 |
| content-service | 8086 | 9096 | 内容内部服务(gRPC,HTTP 仅 actuator) |
| user-service | 8087 | 9097 | 用户画像内部服务(gRPC,HTTP 仅 actuator) |
| console-api | 8090 | - | 控制台 BFF(离线报表 + 系统总览) |
| postgres | 55432 | - | dev-infra recsys 专用 pgvector |
| redis | 56379 | - | dev-infra recsys 专用实例 |
| kafka(可选) | 59092 | - | `scripts/dev-local.sh infra` |
| nacos | 58848 | - | dev-infra,服务注册发现 + rec-engine 配置中心 |
| spicedb(可选) | 58544 | 55052 | `scripts/dev-local.sh authz` |
| prometheus(obs) | 59090 | - | `scripts/dev-local.sh obs` |
| grafana(obs) | 53001 | - | `scripts/dev-local.sh obs` |

> **内部服务化模块**(`ad-serving`/`content-service`/`user-service`):以 gRPC 对内提供能力,rec-engine **代码默认**走 `in-process`(单体)不依赖它们;设 `AD_SERVING_MODE=grpc` / `CONTENT_SERVING_MODE=grpc` / `USER_SERVING_MODE=grpc` 才切到 gRPC 调用(**容器全栈 `--profile apps` 下三者默认已置 grpc**,经 Nacos `discovery:///` 发现)。三者同时暴露 HTTP `/actuator/{health,prometheus}` 供健康探测与 Prometheus 抓取(需 `scanBasePackages` 含 `com.recsys.platform` 启用平台安全链,并在 `recsys.security.permit-paths` 放行 `/actuator/prometheus`)。
>
> ```bash
> # 按需单独起某个内部服务(示例:内容服务)
> mvn -pl recsys-content-service spring-boot:run   # HTTP :8086 + gRPC :9096
> mvn -pl recsys-user-service    spring-boot:run   # HTTP :8087 + gRPC :9097
> mvn -pl recsys-ad-serving      spring-boot:run   # HTTP :8085 + gRPC :9095
> ```

## 在线观测性(Prometheus + Grafana)

推荐链路的在线指标经 Micrometer 暴露在各服务的 `/actuator/prometheus`,由 Prometheus 抓取、Grafana 看板呈现。

```bash
# 1. 在 dev-infra 起观测栈。Java 服务跑在宿主机时由 Prometheus 经 host.docker.internal 抓取
scripts/dev-local.sh obs
# 2. 正常起 rec-engine(:8081)+ behavior(:8082)
mvn -pl recsys-rec-engine spring-boot:run     # 另开终端
mvn -pl recsys-behavior   spring-boot:run
# 3. 打开 Grafana → 看板 "Recsys 在线观测"
open http://localhost:53001    # 默认端口；本开发机覆盖为 3002
```

**核心指标**(`recsys.*`,Prometheus 中下划线命名):

| 指标 | 含义 |
|---|---|
| `recsys_recommend_duration_seconds`(Timer,带直方图) | 编排端到端延迟,tag `rank`/`cold`/`outcome`,可算 P50/P95/**P99** |
| `recsys_recommend_cache_total{result}` | 结果缓存命中/未命中 → 命中率 |
| `recsys_recommend_empty_total` / `recsys_recommend_seen_cleared_total` | 空召回 / 已看过滤把召回池清空的异常计数 |
| `recsys_exposure_total{recall,rank,rerank,cold}` | 分桶曝光物品数(CTR 分母) |
| `recsys_click_total{recall,rank,rerank,...}` | 分桶点击数(CTR 分子) |
| `recsys_rank_total{requested,served,reason}` | 排序策略命中/回退;**模型回退率** = `served=rule` 占 `requested=onnx\|deepfm` 的比例,`reason` 区分 `not_ready`(模型没加载)/`empty`(返回空) |

**在线分桶 CTR** = `recsys_click_total / recsys_exposure_total`(按 `rank`/`recall` 聚合),与离线 `ab-report` 作业互补——一个实时、一个 T+1 精算。每次交付返回 `exposureId`，Redis `expo:id:{exposureId}` 保存精确 user/item/bucket 归因；旧客户端可由 `expo:latest:{user}:{item}` 补齐。CLICK 由 PostgreSQL 部分唯一索引幂等，客户端 bucket 不作为真值。

## 实时特征(Flink,本地 MiniCluster)

`recsys-streaming` 消费 Kafka `behavior-events` 行为流,近实时算两类特征写 Redis,与离线 T+1 作业互补:
实时热度 ZSet `recall:rt_hot`(在线 `HotRecaller` 优先读它,缺失回落离线 `recall:hot`)、用户实时类目偏好 `rt:user:{id}`。

```bash
# 1. 在 dev-infra 起 recsys 专用 Kafka 3.7.1
scripts/dev-local.sh infra
# 2. behavior 以 Kafka 模式起(先幂等入库，再投递 behavior-events)
BEHAVIOR_USE_KAFKA=true mvn -pl recsys-behavior spring-boot:run
# 3. 跑 Flink 实时作业(脚本含 Java 21 所需 --add-opens;首次自动打 fat jar)
bash recsys-streaming/run-streaming.sh --window-min 10 --slide-sec 20
# 4. 打点行为 → 观察实时热度
curl -XPOST localhost:8082/api/behavior -H 'Content-Type: application/json' \
  -d '{"userId":1,"itemId":2959,"action":"CLICK","scene":"feed"}'
docker exec dev-infra-recsys-redis-1 redis-cli zrevrange recall:rt_hot 0 -1 withscores
```

## 并行开发

各 Track 的范围、依赖、验收标准见 `PLAN.md`(历史存档)。原则:
1. 只改本 Track 负责的模块目录;
2. 依赖 `recsys-common` 已定义的契约,不擅自改动(需改先广播);
3. 跨 Track 的下游依赖先 mock,Phase 2 集成时替换。

## 注意

- `.env` 含密钥,已被 `.gitignore` 忽略,**切勿提交**。
- 向量维度统一为 768(`recsys.embedding.dimension`),与 `item_embedding vector(768)` 一致;换模型需全量重灌向量。
