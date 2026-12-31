# docker/ — recsys 应用编排入口

本目录负责 recsys 应用镜像和应用 Compose。PostgreSQL、Redis、Kafka、Nacos、SpiceDB 与观测组件已迁移到相邻的 `../dev-infra`，由 `scripts/dev-local.sh` 统一联动。

```
docker/
  docker-compose.yml         # 应用入口。profiles:apps / console；legacy-* 仅用于基础设施回滚
  docker-compose.local.yml   # 本机观测栈覆盖(端口/抓取目标),gitignore
  Dockerfile                 # 参数化多模块镜像(build-arg MODULE/PORT),8 个 Spring Boot app 共用
  monitoring/                # prometheus / grafana / tempo / alertmanager 配置
  README.md
```

> postgres 的建库脚本(含分库 ds_1 引导 `04b_ds1_bootstrap.sql`)不在此目录,而在 `recsys-offline/sql/`
> —— 它整目录挂进 `/docker-entrypoint-initdb.d`。Docker Desktop(virtiofs)不支持把单个文件嵌套挂进已挂载的
> 目录,故 initdb 脚本必须与 schema 同处一个可整目录挂载的地方(`recsys-offline/sql/`)。

## 相对路径约定(重要)

Compose 里的相对路径按**本文件所在目录(`docker/`)** 解析,不是按你运行命令的 CWD:

- 构建上下文 `context: ..` = 仓库根(Dockerfile 需要全部 `pom.xml` + 源码);`dockerfile: docker/Dockerfile`。
- postgres 初始化:`../recsys-offline/sql`(整目录挂进 initdb;含 schema + 分库引导 `04b_ds1_bootstrap.sql`)。
- 观测配置:`./monitoring/...`。
- 前端:`context: ../console`。

`.dockerignore` 仍留在**仓库根**(它必须位于构建上下文根,否则 `.venv`/`target` 等会被打进构建上下文,拖慢构建)。

## 怎么起

一键(推荐,含本机端口冲突处理 + 健康检查):

```bash
scripts/dev-local.sh up          # 基础设施 + 8 app + 前端,全部容器化
```

推荐通过脚本启动，它会先启动 `dev-infra` 的 recsys 专用兼容栈：

```bash
scripts/dev-local.sh infra       # dev-infra:pgvector/redis/kafka/nacos
scripts/dev-local.sh up          # infra + 8 个 Java 服务 + 前端
scripts/dev-local.sh obs         # dev-infra:观测栈
scripts/dev-local.sh authz       # dev-infra:SpiceDB
scripts/dev-local.sh infra-stop  # 只停 recsys 基础设施，保留数据卷
```

## 端口覆盖

所有**对宿主暴露**的端口都可用环境变量覆盖(容器内部端口固定,不受影响):

| 变量 | 默认 | 作用 |
|---|---|---|
| `GATEWAY_PORT` | 8080 | 统一入口(前端 /api 反代到此) |
| `RECSYS_UI_PORT` | 见 `auth-platform/deploy/platform-ports.env` | 前端 nginx 与 Vite 共用的统一门户入口 |
| `PG_PORT` / `REDIS_PORT` | 55432 / 56379 | dev-infra recsys 专用 pg/redis 宿主端口 |
| `NACOS_PORT` / `NACOS_GRPC_PORT` | 58848 / 59848 | dev-infra recsys 专用 Nacos |
| `PROMETHEUS_PORT` / `GRAFANA_PORT` / `ALERTMANAGER_PORT` | 59090 / 53001 / 59093 | dev-infra recsys 观测栈 |
| `PG_DB` / `PG_DS1_DB` / `PG_USER` / `PG_PASSWORD` | recsys / recsys_ds1 / recsys / recsys | 数据库 |
| `RECSYS_SECURITY_ENABLED` | false(dev) | 本地免登录;生产置 true 并注入密钥 |

`scripts/dev-local.sh` 会从 `scripts/dev-local.env`(gitignore)读取业务/基础设施覆盖，再加载同级 `auth-platform/deploy/platform-ports.env`，因此 UI 端口不能被本地 env 覆盖。直接手动跑 Compose 时应使用 auth-platform 的 `deploy/platform-compose.sh recsys ...`。

## 与 k8s 的关系

`deploy/k8s/` 是生产部署模板(kustomize),复用同一个 `docker/Dockerfile` 构建的镜像。CI 见 `.github/workflows/release.yml`(打 tag 时用 `docker/Dockerfile` 为每个 app 构镜像推 GHCR)。

## 接入已发布的学习型召回

已有目录和行为仍从主库读取。只为推荐引擎加载双塔、MIND、TIGER 与配套图索引时，使用 [compose.recall-bundle.yml](compose.recall-bundle.yml)。该覆盖文件独立于内容向量提供方。需要同时启用 BGE 时参照 [向量和召回发布流程](../docs/plans/recsys-upgrade/SERVING.md#published-indexes)。

1. 确认当前物品编号与模型所属目录一致。按上述发布流程在同一 PostgreSQL 实例的独立库执行 V001 到 V003，使用独立导入账号执行 dataset-import 和 dataset-recall。核对已发布的范围、数据集、清单摘要及各路条数。原有内容向量仍由派生库读取，切换前按 [派生库迁移脚本](../recsys-offline/sql/15_derived_db.sql) 准备 item_embedding 和 user_embedding 并核对原有数据。
2. 为在线读取单设账号，只授予目标库连接、相应 schema 使用权和两张内容向量表、training_v1.recall_release 及五张 recall 索引表的 SELECT。密码使用独立的单行文件，确保容器内 UID 1001 可读。模型目录只放 manifest.json、三份 ONNX、四份 schema 和 mind_item_vocab.csv，禁止挂载训练原始数据。
3. 在本机 scripts/dev-local.env 中配置 RECSYS_COMPOSE_OVERRIDE 指向本目录 compose.recall-bundle.yml 的绝对路径。设置 DERIVED_PG_DB、DERIVED_PG_USER、DERIVED_PG_PASSWORD_FILE、RECALL_BUNDLE_DIR、RECALL_BUNDLE_SHA256。两个文件系统路径均使用绝对路径，摘要须固定到已核对的发布记录。密码文件置于仓库外。切换前保留原配置和镜像。
4. 先执行 `bash scripts/dev-local.sh check preflight`。确认镜像包含独立只读账号支持后，用 `bash scripts/dev-local.sh up --no-build --no-deps rec-engine` 切换，执行 `bash scripts/dev-local.sh check live`。检查引擎日志中三路模型加载成功，再对有正反馈历史的请求核对各通道实际返回。回退时恢复上一组配置、目录和镜像，重建推荐引擎并复验，保留原库与新库。

<a id="openai-catalog"></a>

## 公开电影向量与用户 360

先完成[公开目录向量回填](../docs/plans/recsys-upgrade/QUALITY.md#catalog-openai-vectors)。本地覆盖文件 `compose.openai-vectors.yml` 复用现有召回包挂载和只读账号。引擎只加载发布版本和已算好的用户画像，保留双塔、MIND、图与 TIGER 召回。它不持有 OpenAI 密钥，文本查询不会触发外部编码。需要本地自由文本语义检索时，使用单独的 BGE 编码空间和对应索引。

1. 在独立派生库应用 `V004__vector_status.sql`。向现有派生读账号授予 training_v1 下 vector_release、item_vector_v2、user_vector_v2 的 SELECT。为控制台创建单独的只读登录账号，只授予该库 CONNECT、vector_status_v1 的 USAGE 和函数 `vector_status_v1.has_profile(text,bigint)` 的 EXECUTE。验证其无权读取评分和向量表。
2. 保留原召回包参数。在本机忽略的 `scripts/dev-local.env` 设置 `RECSYS_COMPOSE_OVERRIDE` 指向上述覆盖文件绝对路径。设置 `VECTOR_SCOPE` 与召回包 scope 相同，`VECTOR_VERSION` 为已发布向量摘要。设置 `VECTOR_STATUS_USER` 与 `VECTOR_STATUS_PASSWORD_FILE`，密码文件置于仓库外受限目录并允许容器用户只读。
3. 重新创建 rec-engine 与 console-api，执行 `bash scripts/dev-local.sh check live`。用户 360 只读取当前固定版本的存在性，未发布或读取失败显示未知。MovieLens 用户 1 有画像，442 无画像。样本编号不能代表其他业务身份。
4. 回退时恢复原 `compose.recall-bundle.yml` 与原镜像，重建这两个服务，再核验健康状态。保留向量库，停用专用账号前先确认无使用者。

<a id="recent-vectors"></a>

### 本地近期兴趣向量

在上述公开电影版本下可于本机 `scripts/dev-local.env` 设置 `RECSYS_VECTORS_RECENT=true` 并重建 rec-engine。默认关闭，仅允许 local48 范围的公开目录和普通推荐。切换前核对主库与派生库的影片编号及业务用户编号空间，行为服务以 UTC 写入 user_behavior.ts。禁止用于独立本人试点。关闭开关并重新创建引擎即可恢复长期画像，无需回滚数据库。

- 普通推荐和搜索每次读取已提交的近七天行为，跳过未来事件、曝光、播放及本人专用事件。按事件时间、主键倒序取最多 128 条，物品去重后依次选前 20 个正反馈。点击权重为 1，点赞为 2，四至五星取原分值，按 24 小时半衰期衰减。较新的低评分会覆盖同一物品较早的正反馈。删除记录会触发下次请求按剩余历史重新计算。
- 仅使用固定版本内能匹配到的物品。长期向量权重为 1，近期总权重上限为 2，合并后归一化。没有长期画像时可单独使用有效近期向量。当前请求重复使用同一快照，向量通道、冷启动判断和搜索亲和度不会分别重读行为。该路径绕过结果缓存。沙箱、策略覆盖和本人交付继续沿用各自的路径。
- 每实例最多同时构建四份请求画像，超过上限或读取失败时沿用固定画像。通过 `recsys.vector.recent` 计数观察 applied、busy、unavailable 和 affinity_unavailable。未新增行为写入或外部 API 请求。用户 360 仍显示已发布的长期画像状态，不反映临时请求向量。
