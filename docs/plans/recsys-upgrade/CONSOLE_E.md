# 控制台 E 阶段 · 数据质量、作业与运维

2027-01-02，分支 `feat/console-e`，基线 `4fc9a658`。已核对 A `03aa1791`、B `3351195a`、C `7b9321e7`、D `a4dd4293` 均在主线历史中。沿用各阶段验收记录、既有资源授权、命令协议和 UI 令牌。历史验证不代替本轮实测。实现分为后端 `78eaba85`、控制台 `487080bc`、隔离回放 `94506c65` 和后续时效补充。

## 交给 F 的复核路径

|编号|操作及证据|边界|
|---|---|---|
|#10|从 `/data-quality?q=lab` 选检查历史，查水位、分母、缺失、重复、三类检查及阈值。查看原表后返回原筛选|开启 `--quality-profile` 才全表聚合。behavior-v1 以全部行为记录为分母，用户、物料、动作或时间不全的行计缺失，完整四元组相同只累计多出的行。时限取作业显式参数 `--quality-max-age-minutes=60`（示例）。无时限、未知水位、未来时间、过期、统计失败、未检查、零样本与 0% 分开|
|#26|在 `/reports` 按类型、文件名和 UTC 更新日查原 CSV。发布巡检在 `/reports/release-audit` 按运行状态查，详情携带 run。已完成的指标按运行号生成 CSV，导出前复核读取权，失败记录回作业查原因|旧文件没有运行号，不用文件名或时间猜作业。发布巡检文件是授权指标的即时导出，不写入旧报表库。旧表和趋势比较保留|
|#27、E09|作业列表查看输入依赖、租约、分区和检查点，详情查质量门禁、版本和告警。预检后受理，执行器暂停或失败后先核对原号，按允许动作续办或取消。热配置从 `/ops?tab=tuning` 进入|RELEASE_AUDIT 仅有 VALIDATE、RUN、RESUME、CANCEL。PAUSED 是执行结果，没有任意暂停或脚本执行接口。热配置只读，展示应答引擎本次启动内最多 16 个变更快照，只有 8 个融合字段。Redis 失败保留最后读值，不证明全实例生效|
|E03、E04|从巡检的制品摘要查模型，再核对依赖特征。分别查预期成员、探针、加载、实际采用与回退。版本确认和回执沿用分域授权|同摘要可能有多个版本，须继续核对依赖。无探针、缺成员、缺准入证据或无写权不放量|
|#28、E10|从运行的质量告警进入同源时间窗，在事件详情核对影响、时间线、处理人和回执，再返回运行。观测、诊断按原查询入口检查序列、请求和追踪|门禁和质量告警按运行号，处置按事件号。文件更新或巡检锚点之前 15 分钟的同源事件仅供排查。缺采样、过期或无基线不作因果判断。采集发送与只读独立，本轮未开启真实采集|

## 数据与故障复现

在全新检出安装控制台依赖和 Chromium，准备 JDK 21、Docker、Maven 缓存后运行 `bash scripts/test-console-quality.sh -o`。证据目录由脚本独立输出。测试使用临时 PostgreSQL、Redis、低权限运行投影、实际 Mapper 与控制器，通过回环 HTTP 转至 MockMvc，浏览器不拦截接口。身份和授权为测试替身。另用独占权限服务和隔离 OIDC 链路核验权限与登录，两者与上述回放分开运行。

- 样本见 `scripts/console-quality/seed.sql`。文件 data-quality-lab.csv 的 200 行中缺 2 行、重复 0 行，显示 1.00% 与 0.00%。运行 `10000000-0000-4000-8000-000000000001` 失败，分区 0/1，无成品、无越权续办。末位为 2 的独立运行已完成，但覆盖率 5/10 低于 0.95，质量告警 OPEN。制品 c 匹配，d 排除，依赖 b 缺探针。
- 第三轮认领 quality-1 在数据库提交后模拟丢失回执，POST 500，刷新并重开后 GET 原号 `b2420f93-f678-4ac1-b699-5f5833087234` 返回 200。查账仅一次 CLAIM，作业命令为 0。未决号仅保留在当前标签的会话存储，按身份范围、对象、控制通道隔离，撤权清理，不自动重发。跨标签或清空存储后需走本人历史查询。
- 浏览器替身覆盖指标断点、无记录、403、撤权后导出、并发认领、迟到授权、实例缺失、Redis 中断及恢复、无采样与过期。作业进程恢复、租约接管、回滚与去重另查 JobRunPostgresTest 和 ReleaseQualityPostgresTest。没有向共享环境注入故障。

## 启用与回退

新能力默认关闭。按授权逐项构建 `VITE_CONSOLE_FEATURES`。质量入口使用 data-quality，发布巡检加 job-runs，命令另加 job-commands。先迁移 jobs V012 视图并保持投影账号独立，旧视图缺新列显示未知。registry 与 registry-writes 分开，对应 RECSYS_CONSOLE_REGISTRY_ENABLED、RECSYS_CONSOLE_REGISTRY_COMMANDS。readiness 独立。tuning-history 另需 RECSYS_TUNING_HISTORY、受保护的引擎和组织授权。incidents 与 incident-actions 分开，traces、series、trace-assistant、trace-evidence 沿用依赖。experience-read 不授予 experience-send。

出现异常先停止新写，保留原号查询、日志和运行账，核对完成后再关闭相应宿主。移除新增前端开关并恢复默认构建，关热配置快照和离线统计参数。旧读者可继续使用追加列的视图，不删账、不倒退已应用迁移。涉及撤权时立即停读写和导出。正式集群成员、授权目录、数据时效约定、真实跨服务联动及灰度回退需在目标环境另行验收。未部署，未做投放或资金操作，未启动 F。

## 本轮验收索引

时效补充 `7834bb2c`。本地证据根目录 `~/Downloads/recsys-E-4fc9/`。从 `index.html` 打开 187 张复核截图，31 组覆盖 390、767、768、991、992、1440 宽度，另有一次桌面认领结果。回放逐页校验文档宽度，操作包括抽屉、键盘退出、详情返回与原号回查。未在物理移动设备、系统中文输入法或辅助阅读器上逐项验证。

|证据|实测|
|---|---|
|baseline、red、tokens4、v4-status|核对前置，保存旧版反例。npm ci、令牌检查、lint、类型、单测 396、构建、Chromium 通过。macOS 使用已安装的浏览器依赖|
|v4-default、v4-extensions、v4-decisions、v4-personal、v4-perf、v4-serving、v4-restore|77、56、4、8 个浏览器用例和 14 项预算通过。默认跳过的 2 个冻结排序用例在专用构建通过，已恢复默认构建|
|targeted、target2、expiry-db|首轮 28 项、网关和引擎与控制台复验 23 项、时效补充后离线 PostgreSQL 11 项，均无跳过，含重复执行的用例|
|checks、authz、auth-final|ONNX、契约、持久化边界、错误码、公开错误、运行配置八个脚本通过。独占 console-resources 权限矩阵通过。首次浏览器跳转后读取发现文档失败，改为跳转前验签发者并保留浏览器发现请求和 PKCE 校验。原脚本 test-authorized-flow.py --offline 最终通过，含撤权、Kafka 重复和 Seen 重启|
|lab4、real4|最终回放再次获得一次认领，编号 `ad9abd5f-d361-42f6-9621-3984b0ebe105`，只查原号。其他五个宽度仅查询。未在同一条链路中验证正式 OIDC、全部网关及多实例故障切换|
|verify、verify.code、surefire-counts|2027-01-02 08:22 +08:00 完成 mvn -B -e clean verify，24 模块 BUILD SUCCESS，Surefire 2296 项中 2276 通过、20 跳过、0 失败、0 错误。Failsafe CategoryEnricherArtifactIT 另通过 1 项。质量、作业、版本、事件、网关及热配置定向组均无跳过|

全量构建的跳过项为 DatasetBuildPostgresTest 9 项、DatasetFeaturesPostgresTest 2 项，以及 DfmCvrServiceTest、UpliftServiceTest、PostgresIntegrationGateTest、R9RecallPostgresTest、SandboxExposureBrowserFixtureTest、ClickConversionBrowserFixtureTest、ReconciliationBrowserFixtureTest、NaturalExposureBrowserAcceptanceTest、FeedExposureBrowserAcceptanceTest 各 1 项。本轮未在本地另开广告资金、自然与混排曝光专项。CI 独立按主线工作流核对。回退时保留未决命令查询直至核清，再按上文关停扩展。默认构建已复原，没有演练生产回滚。
