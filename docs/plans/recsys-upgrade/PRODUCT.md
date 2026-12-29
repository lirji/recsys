# 个人推荐与搜索详细设计 · 34～41

[实施顺序](PLAN.md) · [接口与数据约定](CONTRACTS.md) · [界面](CONSOLE.md) · [验证手册](VERIFICATION.md)

新增本人入口是 Q7 的建议形态。调试页按 27 运行，不提供真实偏好写入。本人操作由网关和业务方双重绑定，参考 [本人契约](CONTRACTS.md#personal)。涉及本人搜索的完整发布必须满足 34 的硬限制，即使先在调试台验证 38。

<a id="item-34"></a>

## 34 本人反馈和屏蔽

**落点。** `recsys-user` 新增 `PreferenceService.java`、`PreferenceMapper.xml` 与 `db/preferences/V001__preference.sql`，`recsys-user-service` 新增受限读写适配，`user.proto` 追加独立 RPC。引擎 `RecommendOrchestrator.java`、`SeenItemsFilter.java`、`RecCache.java` 与重排后最终过滤增加独立硬限制层。用户 API 由引擎经既有 user gateway 调用，保持进程内和 gRPC 一致。

**数据与流程。** 同库建立 `preference_head(scope,subject,revision)`、`preference_rule(scope,subject,ruleId,kind,targetType,targetId,active,expiresAt,version)`、命令回执与待发事件。以用户行串行更新，活动规则按主体、类型、目标唯一。提交绑定本次交付和物品，类目由交付快照解析。NOT_INTERESTED 暂时降低单物品权重，LESS_CATEGORY 降低类目，BLOCK_ITEM 硬排除。期限与强度待 Q7。撤销指向原规则及版本，成功推进偏好代，不能撤他人记录。

**判定。** 先从有权候选中排除硬限制，再打软权重，普通已看兜底仅从仍合规的池恢复；缓存命中、相关内容、搜索、会话与补位再次校验。硬限制未知返回不可用，全部屏蔽允许空。已签发交付保存原事实，重开历史按最新权限遮蔽，不新建回执。

**验收与回退。** 两设备同时提交/撤销，重复命令仅一个变更，同号异义拒绝。操作成功后新请求已屏蔽项为零，软降权可恢复。关新增写仍读已存硬规则，老实例无法执行限制时摘除本人流量。

<a id="item-35"></a>

## 35 会话推荐

**落点。** 行为端新增 `SessionEventService.java`，实时模块新增 `SessionProjection.java`，引擎新增 `SessionInterestScorer.java`，与原 `FeatureRedisSink.java` 的全局窗口分开。前端新增 `useSessionSignals.ts`，须独立获准，不复用体验监控授权。

**数据与流程。** 服务端签发与主体、设备和范围绑定的短期会话引用。事件带唯一号、交付号、类型、发生及接收时间、序号，停留仅计可见且聚焦区间，播放按会话进度去重，限制单条时长。按事件时间有界去重，只消费已授权 LIVE 行，历史恢复不得刷新当前兴趣。Redis 保存会话代、最近 K 个不同物品及类目衰减和，闲置截止与最晚到期取较早值。跨设备默认隔离。

**计算。** 权重按行为类型乘 `exp(-ln(2) × age / halfLife)`，归一后限制会话贡献上限。K、半衰期和上限随策略版本冻结。会话缺失回长期画像，硬屏蔽在最终返回前再核对。会话路径旁路完整结果缓存，或以会话代隔离。

**验收与回退。** 连续两类偏好切换、乱序、重复、隐藏标签、登出与撤销分别核对排序和删除结果。按前后曝光窗口对照多样性，不让首个点击锁死内容。关增益后停收，清理到期会话与投影。

<a id="item-36"></a>

## 36 可披露推荐理由

**落点。** `RecommendExplain.java`、`RecommendOrchestrator.java`、`NaturalDeliveryService.java`，新增 `PublicReasonProjector.java` 与 `RecommendationReason.tsx`。保留管理员分数明细，个人页仅接收白名单理由。

**流程。** 冻结最终入选物品的一组可披露来源、模板版本、标签引用和有效期。同一物品有多路贡献时依策略选一个可证明的主要信号；有真实兴趣标签才展示“符合你选择的类型”，有当前热榜依据才展示“近期热门”。仅有向量匹配可用中性相似理由。不能由分桶名推断原因。私密标签、他人行为、价格、原始特征和内部得分不公开。详情请求重新校验主体、交付、偏好和内容有效性。

**验收与回退。** 对冷启动、纯热门、不同回退、缓存、新旧模板逐项查证。缺依据不显示具体原因，越权无返回。关闭理由面板不影响列表、反馈与屏蔽，删除政策适用于理由快照。

<a id="item-37"></a>

## 37 多目标优化

**落点。** `GenSamplesImprJob.java`、`AsOfFeatureBuilder.java`、`train_mmoe.py`、`train_ple.py`、`RankRouter.java` 与融合配置，新增 `MultiObjectivePolicy.java`。既有 click/like 多头保留原模型版本，新头使用独立输出 schema。

**标签。** 点击与有效曝光对齐，时长取去重后有效播放、按内容时长封顶，完播分母为可核对时长的有效播放，收藏需明确 LIKE 与收藏是否同义。长期留存按独立用户和成熟观察窗计算，先用作实验保护指标。缺测值用掩码，禁止当零。训练分区只读决策时可见特征。

**排序。** 先限制合格候选，再校准各目标到可比范围。按场景对点击、归一化期望播放、完播与收藏加权，减重复与疲劳项。条件概率乘相应上游概率，避免将条件预测直接相加。冻结非负权重、总和、校准版本与多样性约束。缺必需头则整组回到基线，不能临时改变比较口径。

**验收与回退。** 用已知权重样例逐项还原分数，检查缺标签、长视频偏置和新用户分层。离线看校准、排序和覆盖，线上依据 12 的预注册指标与留存约束决定。回切完整基线，保留目标分解和原模型。

<a id="item-38"></a>

## 38 中文相关性

**落点。** `QueryUnderstandingServiceImpl.java`、`QueryTokens.java`、[ItemCatalogMapper.xml](../../../recsys-content/src/main/resources/mapper/content/primary/ItemCatalogMapper.xml)、`LexicalRecaller.java` 和 `IdfJob.java`。当前标题 FTS 使用 english。新增 `TitleAliasIndexer.java`、`SearchRelevanceScorer.java`，避免破坏 [通用排序接口](../../../recsys-common/src/main/java/com/recsys/common/rank/RankService.java)。

**数据。** 内容库新增 `search_alias(scope,generation,itemId,locale,kind,norm,source,revision,deleted)`，唯一 (scope,generation,itemId,kind,norm)，按规范词和前缀索引。中文标题、译名、原名、拼音全拼/首字母来自许可字典，经大小写、全半角、空白、年份规范化。分词词典和 IDF 使用同一版本。有效目录变更按递增版本更新，删除优先并保留墓碑。缺中文语料时先构造合成评测集。

**计算。** 精确片名、别名、分词覆盖、短语顺序、年份和编辑距离生成 query/document 特征，拼音低于精确匹配。保留英文 FTS 和停词处理。固定训练与人审测试集，按词族去重切分，单列同名、歧义、数字、繁简、拼写、无结果和长尾。建议双人四级相关性标注，分歧复核。

**验收与回退。** 报告 NDCG@10、MRR、Recall@K、零结果率、尾延迟及置信区间；固定精确片名样例首位正确，英文基线不超预注册退化容忍。新词典不达标切回旧索引，个人硬限制仍生效。

<a id="item-39"></a>

## 39 联想与零结果

**落点。** `recsys-query` 新增 `SuggestionService.java`，内容侧新增 `SearchPrefixMapper.xml`，引擎新增 `PersonalSearchController.java`，控制台新增 `SearchSuggest.tsx`。只从已授权标题、别名与达到审批门槛的聚合热词生成候选，默认不用个人搜索史。

**流程。** 组合输入结束后防抖，限制前缀长度、每主体频率和条数。排序按精确前缀、质量、时效与去重，屏蔽或下架候选复核后才能展示。输入序号与身份代同时校验，旧响应作废。选中仅填词，确认才查询。零命中时依次提供恢复原词、纠错建议、放宽筛选和明确标识的相关推荐，不把替代内容算原词命中。

**验收与回退。** 中英文输入法、快速删词、慢旧响应、同音、敏感词、键盘、无可用热词及断网下均可直接搜索。联想不记正式曝光。网络不稳定时可关闭建议查询，保留完整文本搜索。

<a id="item-40"></a>

## 40 混合检索和精排

**落点。** `LexicalRecaller.java`、`SemanticRecaller.java`、`MultiChannelRecallService.java`，新增 `SearchFusion.java`、`CrossEncoderReranker.java` 和离线相关性回放。保留原推荐融合，查询场景单独选策略。

**计算。** 词法、向量各取受限 TopK，按 itemId 去重并保留每路名次。采用加权 RRF，分数为各路 `weight / (k + rank)` 之和，缺路项贡献为零，稳定按分数再按 ID。仅对融合前 N 个合法候选批量执行 query-title Cross-Encoder，锁定分词器、长度、输入和归一化。重排只改候选顺序，先精排前 N、其余保持原序，不让尾段越权或重复。预算不足跳过精排。

**验收与回退。** 对同一评测集依次跑词法、向量、融合、融合加精排，报告相对增益与耗时。超时用融合序，向量不可用退词法，双路故障显示来源不可用。关精排、关融合可独立回退，记录实际路径。

<a id="item-41"></a>

## 41 多模态搜索

**落点。** 复用 `EmbeddingClient.embedImage`、[MultimodalBackfillJob](../../../recsys-offline/src/main/java/com/recsys/offline/MultimodalBackfillJob.java)，新增 `ImageQueryService.java`、`ImageSearch.tsx`。当前可选接口允许不支持图片，现有回填可能部分成功。新增独立索引代，禁止直接改线上单版表。

**流程。** 核实海报授权和图文模型能力，先做图图、文图探针。仅同一编码空间且同版归一化向量允许线性融合，否则独立查询后按 40 融合名次。保留无海报物品的文本路径。用户主动提交后先检查允许格式、实际解码、像素、字节和并发上限，去元数据再在获准环境计算。限时内存处理优先，临时对象只属于本次主体；取消、异常、到期及撤销均触发清理。禁止采集图片正文、原文件名和外部图片链接。

**验收与回退。** 固定合法海报、无图、错空间、超限、解码失败、取消与中途撤权。检查索引完整度、图搜召回及临时对象清零。关闭上传和模型读取后仍可文字查询，清理任务独立保留。

<a id="alias-pilot"></a>

## 词典检索试点 · 2026-12-29

在隔离目录库手动执行 [别名表脚本](../../../recsys-content/src/main/resources/db/search/V001__aliases.sql)。使用内容侧许可词条与 [TitleAliasIndexer](../../../recsys-content/src/main/java/com/recsys/content/TitleAliasIndexer.java) 写入，拼音和首字母直接来自字典。别名变更需逐条撤销旧规范词并加入新词。相同修订号删除优先，迟到事件不能恢复已删除的词条。完整核对后，使用 recsys.search.alias-version 指定 scope:generation。切换范围只由服务端配置控制。清空配置退回原全文查询。

同一物品按最高分合并，支持全半角、空白、年份、精确命中和两字符以上的前缀。优先匹配标题、译名、别名、拼音与首字母，查询时关联实际目录。按分数降序和物品号升序排列。只对当前词典做查询，不自动翻译、收集输入记录或下载语料。仍缺授权全量词典、同步水位、删除传播演练、分组离线指标、个人屏蔽及联想展示。

<a id="personal-principal"></a>

## 本人身份和偏好权威 · 2026-12-30

**身份。** 网关与业务服务的 RECSYS_PERSONAL_ENABLED 默认关闭。显式配置同一 RECSYS_INTEGRATION_SCOPE、非默认内部密钥和已启用的安全链。网关须固定 Casdoor 签发方、组织、受众及 RECSYS_PERSONAL_CLIENT_ID。本人通道仅接受带 `normal-user` 与 `access-token` 声明的用户令牌。多受众时 `azp` 必须与获准客户端一致。共享应用签发 `azp` 为基础应用号时，要求仅有一个受众，精确等于 `基础应用号-org-组织` 和已配置的授权客户端。完整组名只能来自本组织。/api/me 使用独立场景和不超过 30 秒的内部身份，只携带本人引用、来源和可选会话引用。原始登录标识和管理员角色不向下游传递。缺少 oidc 会话 sid 时不启用会话信号。

**绑定。** 在用户主库已有 app_user 后执行一次 [偏好迁移](../../../recsys-user/src/main/resources/db/preferences/V001__preference.sql)。由授权登记人按 [PersonalIdentity](../../../recsys-common/src/main/java/com/recsys/common/personal/PersonalIdentity.java) 生成引用，绑定获准用户、来源、许可截止、授权引用和规则权重。未登记或已过期一律拒绝。read、回查、命令均实时核验。禁止浏览器自绑用户或改变授权。授权审核关闭新增规则后已经生效的限制仍需执行。

**写与回退。** 用户权威另开 RECSYS_PERSONAL_PREFERENCE_WRITES，且绑定的 write_rules 必须有效。每个主体按头行串行，原号回放优先核验已提交的意图，版本冲突返回 409。规则、版本、回执和待发通知同事务。超出 500 条有效规则不截断，读取失败不返回空规则。采用 gRPC 时 RECSYS_SECURITY_SERVICE_NAME 在推荐引擎固定为 recsys-rec-engine，接收端只接受通过服务身份校验的调用，不对写请求做透明重试。回退先关闭写，保留原号查询和硬限制。后续旧版本不具备限制能力时必须停本人取流。

隔离测试用两个虚拟设备、不同来源和跨组织声明验证，覆盖续期、撤销、授权到期、通知写失败回滚、停写后原号回查。测试不授予真实客户端、组织或用户试点权。

<a id="session-pilot"></a>

## 35 受权短期兴趣的隔离验证

行为库在 30b 原有结构后应用 `db/personal-receipt/V002__personal_sessions.sql`，引擎库应用 `db/personal-delivery/V002__session_usage.sql`。两端均显式设置 `recsys.personal.enabled`、`recsys.personal.sessions-enabled`，引擎通过 `recsys.personal.behavior-url` 查询会话，行为端通过 `recsys.personal.engine-url` 只核对授权与原目标。仅用户绑定拥有 sessions、measure 且登录含受信 sid 时可用。旧行为、体验采集及沙箱权限均不授予会话能力。

1. 在独立 streaming 进程以 `--sessions=true`、`--scope`、`--source-id`、`--kafka`、`--redis-host`、`--redis-port`、`--checkpoint-dir` 指定来源引用、独占主题所在集群、Redis 和可恢复的持久路径。默认选择隔离来源，不能同时选择长期 reliable 模式。仅允许授权生产者写对应的 `personal-session-v1.me-ISOLATED-<scope>` 主题。行为端按 30b 开启独立投递器。
2. 行为端 `recsys.personal.session-ingest` 控制受理，引擎 `recsys.personal.session-gain` 独立控制增益。所有开关默认关闭。UI 使用 `PUT /api/me/sessions/{id}` 开启或关闭，交付须携带签发的 sessionRef。事件提交到 `/api/me/session-events/{id}`，上报正整数 seq、原 deliveryId、字符串 itemId、kind、毫秒 occurredAt、durationMs、visible 和 focused。两类命令均支持原路径 GET，撤权后仍可由同设备关闭。
3. 版本 session-v1 的隔离测试参数为闲置 5 分钟、最长 30 分钟、允许过去 120 秒内的乱序事件，每会话最多 200 个有效事件、最近 20 个不同物品。CLICK 仅认合格点击，DWELL 仅认有合格可见依据的不重叠前台区间，PLAY 取同物品更高进度，均限制 60 秒。序号同义重投不刷新活跃时间。投影按服务端版本整批替换，关闭时去掉兴趣负载并保留至绝对期限的关闭标记。已发送快照和命令按隔离测试的一天保留期有界清理，暂停或未决投递须对账处理。
4. 计分采用 120 秒半衰期，单次点击权重 1，停留 15 秒、播放 30 秒各达到权重 1，每项封顶。各类目按衰减得分求和，分母取总分与 3 的较大值，最高增益为原分数绝对值的 15%。在交付事务中登记政策、会话代和增益状态。没有新鲜投影时加分为零。过期、跨设备、硬屏蔽和被撤销的授权不能通过该会话签发。停用时先关增益，再关受理，保留回查、关闭、发送、投影和清理直至存量收尾。

`PersonalSessionPostgresTest`、`PersonalDeliveryPostgresTest` 和 `SessionInterestScorerTest` 验证并发、拒绝、回滚、撤权、类别切换和衰减。`SessionProjectionTest` 用真实 Kafka、Redis 和 Flink 验证同代冲突、乱序、绝对 TTL、关闭后从旧检查点恢复及继续消费。上述参数仅供隔离验证，正式窗口、保留期、增益和多样性阈值须在 Q7 中单列。

<a id="objectives"></a>

## 37　隔离五目标排序

**从可见样本生成标签。** `--job=objective-samples` 需要 [冻结反馈](QUALITY.md#frozen-feedback) 的 `--observations`、`--observations-sha256`、同批的 `--targets`、`--targets-sha256`、截止秒 `--cutoff` 和新的绝对文件 `--output`。仅使用交付时已经可读的五维特征。侧表格式见 [ObjectiveSamplesJob](../../../recsys-offline/src/main/java/com/recsys/offline/ObjectiveSamplesJob.java)，绑定来源、范围、数据集、特征版本、授权引用和主输入摘要。正式来源还要逐一匹配环境中两个批准摘要 `RECSYS_VERIFIED_OBSERVATIONS_SHA256` 与 `RECSYS_VERIFIED_OBJECTIVES_SHA256`。样本只写私有新文件，保留具体特征数值，仍需按输入审批范围保管。

点击额定分母为有效可见，播放、收藏须有同一物品与主体的实测覆盖和合格点击。播放在首次合格点击之后、归因上限之前。合并同号重投及重叠的内容进度区间，按可核实时长封顶，覆盖全部内容才算完播。没有时长只用播放头。未采集的收藏保持空值，LIKE 不推定为收藏。用户首次可见后第 7 至第 8 个整日之间的回访，每人最多计一次，未成熟不记流失。分区按可见时刻排列，归因跨越边界的行剔除并计数。

**推理与回退。** [训练器](../../../recsys-offline/train/train_objectives.py) 使用与既有双头模型分开的 MMoE、有效标签掩码、独立校准分区和动态批 ONNX。输出列依次为点击、点击后播放、播放后的期望观看比例、播放后完播、点击后收藏。对权重和为一的非负向量，令 c、p、w、e、f 为上述五项，得分为 `a·c + b·c·p·w + d·c·p·e + g·c·f - 重复惩罚 - 疲劳惩罚`。重复以已看为准，同步且已启用增益的会话才按同类不同物品数累计疲劳，五件封顶。应用偏好后限制同类总数。资格过滤早于打分，未取到完整输入、模型不符、缺头或非有限值均整页回原融合。原排分、旧模型和搜索不受影响。

执行 [V003](../../../recsys-rec-engine/src/main/resources/db/personal-delivery/V003__objectives.sql) 后，需同时启用本人隔离测量、`recsys.personal.objectives.enabled`、绝对目录 `directory`、独立 `sha256` 和匹配的 `recsys.feature.release`。同一 scope、source、政策、实验版本在 `objective_release` 有唯一未过期的批准清单，且本人有测量授权，才可对信息流启用。登记时固定版本，提交时重查，撤权后不得落下半页或得分。只按实际交付物品保存分解，个人页面不披露内部数值。关闭批准条目或服务开关退回原融合，保留审计。正式可见来源禁止启用该试验。

**复现。** 在安装了 `requirements-deepfm.txt` 的本地环境用下列命令生成合成数据。JVM 测试另外提供输出目录下的 bundle 和训练日志独立记录的清单摘要。若仅运行样本导出可加 `--samples-only`。

```sh
python3 scripts/check_local_objectives.py --jar "$OFFLINE_JAR" --output "$NEW_PRIVATE_DIRECTORY"
mvn -B -pl recsys-rec-engine,recsys-offline -am test -Dsurefire.failIfNoSpecifiedTests=false \
  -Dtest=ObjectiveSamplesJobTest,MultiObjectivePolicyTest,ObjectiveModelIT,ObjectivePilotIT,PersonalDeliveryPostgresTest \
  -Dobjective.dir="$NEW_PRIVATE_DIRECTORY/bundle" -Dobjective.sha256="$OBJECTIVES_SHA256"
```

本地同一批 2,400 个隔离样本分为 1,200 训练、600 校准、600 留出。7 日留存演算 212/600，只验证计数。五头在真实 JVM 与 Python 三个固定向量上核对。留出点击、条件播放、完播和收藏 AUC 约为 0.685、0.709、0.686、0.660。观看比例采用均方误差，约 0.060。完播校准误差从 0.038 升至 0.109。分母、长短内容、冷暖用户、校准前后误差逐项写入 evaluation.json。该结果不可作为正式校准改善、收益或上线证据。
