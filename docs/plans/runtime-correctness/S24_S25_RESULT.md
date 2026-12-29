# S24 和 S25 实施与复验

适用范围为单一隔离实例、合成样本和 Testcontainers。所有新增诊断默认不启用。不得把这些结果用于开放采样、生产切换、投放或收益结论。真实环境的权限、保留期、制品清单和目标须由对应责任人提供。本文对应 [后续设计](FOLLOW_UP_DESIGN.md) 的 V22 至 V24。

## S24 排序路径

1. 仅在获准的隔离库应用 [补充表](../../../recsys-rec-engine/src/main/resources/db/rank-evidence/V001__rank_evidence.sql)，给采集账号该表写权限，给受限导出账号只读权限。表中没有用户、物品或特征，只能在授权范围内按 exposure_id 关联。未确定访问者和保留期时保持关闭，纯合成演练使用结束即销毁的数据库。
2. 同一发布批次固定规则构建号、模型文件和实验版本。隔离实例设置 `recsys.rank.evidence-enabled=true`、`recsys.rank.evidence-build=<规则构建号>`。全局可以保留 v1。实验 rank 层两个桶参数 strategy 分别明确配置 v1、onnx。只为普通旧推荐交付旁路结果缓存的读写，查询、策略覆盖、解释与自然候选不采集这份证据。流量放大前需另测双臂容量。
3. 实际模型版本取加载字节的 SHA-256。未就绪或空结果回退保留原请求臂、实际规则构建号和原因。旧交付先写入成功才尝试写证据，失败计入 `recsys.rank.evidence.failures`，导出必须左连接，缺证据禁止按当前部署回填。旧交付和自然沙箱都不能成为正式可见曝光来源。
4. 关闭开关并重启即可退回既有路径。停写后按批准策略清理，处理保留与删除义务前不要删除证据表。

## V22 隔离复算

由受限导出方提供单范围、单来源、单场景的冻结 JSON 和事前固定的 SHA-256。快照只允许实验内不透明标识，不得把凭据、原始登录身份、完整特征或明文事件写入项目。作业只读文件，限 32 MiB，拒绝摘要冲突、同号内容异变、重复字段与缺失必需字段。摘要证明文件一致性，不能证明来源获批。下面的合成空窗可用于验证无基线降级。

```json
{
  "plan": {
    "scope": "isolated", "source": "SYNTHETIC", "scene": "home",
    "version": "v3", "build": "b3",
    "modelSha": "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa",
    "start": 100000000, "end": 100000100, "preDays": 1,
    "horizon": 20, "watermark": 100000119, "holesClosed": true,
    "sourceAccepted": 0, "minUsers": 2, "alpha": 0.05, "power": 0.8,
    "mde": 0.01, "maxFallback": 0.1, "maxContamination": 0.1
  },
  "exposures": [],
  "clicks": []
}
```

|内容|契约|
|---|---|
|plan|source 仅 SYNTHETIC、SANDBOX、LEGACY_DELIVERY。start、end、horizon、watermark 使用 UTC 毫秒，均为左闭右开边界。sourceAccepted 为源端同窗合格去重曝光数，不含预实验。mde 和 power 为事前设计输入，minUsers 为设计方给出的每臂用户门槛。|
|exposures|每条包含 id、user、item、at、traffic、accepted、arm、version、requested、served、reason、artifact。arm 从权威分组取得，实验前的分组和路径字段可显式传 null，实验内路径缺失保留 ITT 并计缺口。traffic 与来源不符的记录排除。|
|clicks|每条包含 id、exposure、user、item、at、traffic、verified、arm。exposure 为曝光号。verified 只接受权威服务端验证结果。没有权威关联时不得凭最近曝光或客户端分桶推断。|
|输入示例|[AbEvidenceTest](../../../recsys-offline/src/test/java/com/recsys/offline/AbEvidenceTest.java) 固定逐用户真值，覆盖恢复重投、跨桶、回退、迟到、同号冲突、零基线、重算不覆盖与输出脱敏。|

在隔离工作目录中运行已构建的离线应用。

```sh
java -jar "$OFFLINE_JAR" --job=ab-evidence --snapshot="$SNAPSHOT" --sha256="$FROZEN_SHA256"
```

- 统计按时间和曝光号排序，首个合格曝光确定用户 ITT。点击须匹配来源、主体、物品、桶和时间窗，按曝光去重。预实验协变量只使用归因期在实验开始前已结束的曝光。
- CSV 前五列兼容旧观测格式，保留原始两臂，额外列记录输入摘要、污染、回退、缺失、阈值、样本、差值、方差、用户聚类区间和双侧检验。重算不会产生发布权限。零基线 lift 留空，证据缺口见 blockers。禁止写入旧显著性结论，状态固定为 DIAGNOSTIC_ONLY。
- 默认写 `eval/ab-evidence-<UUID>.csv`。已启用 B3 时要求 `recsys.integration.scope` 与快照一致，`recsys.offline.experiment-context.zone=UTC`，使用原报表绑定的暂存、冻结片段与新运行号。补洞后用新摘要重新执行，不覆盖旧文件。生产数据的接入和验签尚无指定契约。

## A5、R7、A7

- A5 使用 `--job=ad-attribution --audit-touches --model=linear --click-window-days=7 --view-window-days=1`。无触点单列为 unattributed，不虚构 CTA。核对 MTA 加无触点数等于转化数，CTA 加 VTA 等于 MTA。原命令保留六列口径。独占 PostgreSQL 测试覆盖乱序输入、重复触点、跨广告、两个用户、多笔转化和改变窗口后的分摊。
- R7 在独占 PostgreSQL 和 Redis 上先物化两用户两物品，再训练两曝光一正反馈的模型。核对固定候选特征不同、LinUCB 分数顺序、相同特征并列及缺模型零降级。这里只验证区分度，不估计真实探索收益。
- A7 保持采集、计费和线上评分边界。训练读取时复核用户不跨 split、两侧均有双臂正例、分组与结果为二值、propensity 有限且位于 (0.01, 0.99)。AUUC 按含原点的梯形面积除样本数计算，同分组使用期望次序，Qini 减去对应随机基线。额外输出分段 IPW。新旧 AUUC 数值口径不同，禁止混合比较。未运行真实训练、未替换任何模型。真实随机化、独立结果、成熟期、control 无投放和无扣费仍须受控环境核验。

```sh
mvn -am -pl recsys-rec-engine,recsys-offline test -Dsurefire.failIfNoSpecifiedTests=false \
  -Dtest=RankEvidenceTest,NaturalCandidatesTest,EngineInputsPostgresTest,ExposureLoggerTest,AbEvidenceTest,AbStatsTest,AbReportJobTest,ExperimentReportBindingTest,AdAnalysisPostgresTest,MultiTouchAttributionTest,BuildFeaturesPostgresTest,BanditStatsPostgresTest,BanditScorerTest,UpliftAssignmentServiceTest,UpliftSamplesPostgresTest,SimAdUpliftDataPostgresTest,UpliftServiceTest,BiddingServiceUpliftTest
(cd recsys-offline/train && .venv/bin/python test_train_uplift.py)
```

没有本地 ONNX 文件时模型实测可能跳过。核验前检查对应 Surefire XML 的 skipped，不能将跳过计为通过。

## V23、V24 联合恢复

```sh
scripts/test-recovery-matrix.sh
python3 scripts/recovery_evidence.py "$ISOLATED_RECOVERY_JSON"
```

矩阵串行运行独占组件测试并核验每份 Surefire XML，可把快照作为首个参数同时检查。[测试样本](../../../scripts/test_recovery_evidence.py) 是 JSON 契约的可执行示例，不可用作审批记录。[核验器](../../../scripts/recovery_evidence.py) 仅计算，不写数据库、不操作位点、不发请求。

|阶段|操作和停止条件|
|---|---|
|切换前|独立记录 in-process、grpc 两个 run，写入方依次为旧、停、单一新、停、旧。先封旧签发，再接新命令。原资格回查、回执、到期和投影保留。faults 列出实际完成的断点，不能用计划替代实测。|
|资金|accounts 按账户、币种、上海预算日列期初和最终金额，均用百万分之一货币单位整数。obligations 为全量资格，含期初已收费。ledger、回执、Outbox、Inbox、投影按原身份核对。重复、未知、未排空、跨日错账、超过上限均阻断。|
|恢复|refs 记录新旧镜像、客户端、事件、备份、配置和密钥版本引用、迁移、撤权、删除、checkpoint。restoredRefs 核对实际恢复版本，不传密钥。offsets 记录集群、主题、组、分区和已确认下一位点。resumed 对应最早保留、启动、末尾和投影下一位点。缺历史时禁止跳读，须先以原事件号受控补齐，再取新快照。|
|目标|faultMs 到 checkedMs 为完成可用及必要对账的 RTO，drainedMs 另列。各源连续恢复点与提交点之差同时计时间和条数。billing、natural、catalog、seen、features 都需要独立摘要及批准目标。摘要必须覆盖对应资格或事实、版本、墓碑与删除状态。|
|解释|退出码 0 表示所给输入在目标内，1 表示超出目标，2 表示证据不完整或矛盾。switchAuthorized 恒为 false。工具不鉴别外部审批真伪，不会切换生产。|

真实组件演练在专用容器使用全新测试账户。三类结算各产生已提交未发送事件与一笔待办预占。pg_dump 后 pg_restore 到同容器内新数据库，逐表核对行内容。Kafka 以原事件号投递，投影后未提交位点即重读，核对每类各一笔账本与投影，收费合计 0.600006、待办预占 0.300000。2026-12-29 本机复验从停写到新库验完为 1,113 毫秒，从停写到投影排空且完成对账为 7,016 毫秒，冻结源中未丢行。计时包括按该夹具新建库和 Kafka 主题，不含应用启动时间。过期释放和恢复命令回查由单独用例覆盖。这些样本没有代表真实宿主切换、外部撤权同步或跨源连续恢复点，不能作为正式 RTO/RPO 达标证明。

### 2026-12-29 本地验证记录

恢复验证分批运行，复用先前已执行的同一组件证据，未重复计算用例。最后一批独立 Maven 快照串行运行 20 分 19 秒，88 项全部通过，失败、异常和跳过均为 0。

|验证范围|通过数|依据|
|---|---:|---|
|资金与恢复|12|ReconciliationPostgresTest 11，新库恢复和重复投影 1|
|Seen|26|SeenRecoveryKafkaRedisTest 19，SeenRecoveryPostgresTest 7|
|目录生产|10|CatalogLeaseExitTest 2，CatalogRecoveryTest 8|
|目录投影与在线对账|25|CatalogProjectionPostgresTest 13，CatalogProjectionKafkaTest 7，ReconciliationOnlinePostgresTest 5|
|行为|11|NaturalEventsKafkaTest 5，BehaviorEventsKafkaTest 6|
|实时特征|4|FeatureRecoveryTest 4，含 Redis 中断及 checkpoint 恢复|

先前独占组件复用 BudgetAccountPostgresTest 13、ClickSettlementPostgresTest 23、ConversionSettlementPostgresTest 24、原 BillingRecoveryPostgresKafkaTest 8。点击过期待办用例在高负载下两次出现首笔先到期，已将测试改为先确认等待回执状态，再准备第二笔报价，使用五秒测试窗口，原失败用例复跑通过。未修改业务有效期。总控在同一轮集成复验中又完整通过 Click 23 项和 Conversion 24 项。两批共覆盖 15 个测试类的 156 个不同用例。

V22 新增统计用例 4 项、排序装配与回退 3 项、含试点旁路的自然候选 5 项、交付存储 9 项、A5 选定的两个真实库用例、R7 特征物化到排序的真实 PG/Redis 用例及 A7 两项合成训练校验均通过。恢复快照核验包含 14 类异常注入及重复 JSON 字段拒绝。推荐默认及非缓存条数测试曾在并行负载下出现空结果，总控最终集成复验 RecommendIntegrationTest 6 项全部通过。上述数字均为隔离测试结果，未计入真实流量或生产准入。
