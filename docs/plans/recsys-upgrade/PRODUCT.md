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

<a id="search-lab"></a>

## 38～40　词典、联想和独立检索试验

**开启与撤销。** 在隔离内容投影上顺序装入 [V001](../../../recsys-content/src/main/resources/db/search/V001__aliases.sql) 和 [V002](../../../recsys-content/src/main/resources/db/search/V002__title_dictionary.sql)。每个范围和词典代先由所有者登记冻结数据摘要、批准引用、分词版本 title-grams-v1、初始摘要为 64 个 0、有效期，默认不允许读取。新代与旧别名写入任务分开。内容所有者独占写权限，检索方只读。输入使用 [TitleDictionary.Change](../../../recsys-content/src/main/java/com/recsys/content/TitleDictionary.java) 定义的 JSON 文档，完整替换每件物品，删除必须传空词条数组。单批最多 500 件，每件最多 32 个词。只有标为可联想的词条可向用户展示。不得从私有检索历史补词或自动生成拼音。

[title-dictionary](../../../recsys-offline/src/main/java/com/recsys/offline/TitleDictionaryJob.java) 使用独立 PostgreSQL 的 DATASET_JDBC_URL、DATASET_DB_USER、DATASET_DB_PASSWORD 和固定的 DICTIONARY_SCOPE、DICTIONARY_APPROVAL。初次完整导入传 `--chain-dir` 与 `--chain-sha256`。清单和各批文件均以自身 SHA256 加 .json 命名，清单含 schema=1 和按顺序列出的 batches 摘要数组。先验证连续性和全部文件，逐批锁定进度再写，重跑核对同一前缀。后续单批传 `--change` 绝对路径与 `--change-sha256`，每批包含上一批摘要及下一个 revision。两种模式均传 `--dataset-id` 和 `--generation`。同号异文、缺批、乱序、错代、错授权、写入失败均不能跨过进度。大批初建在未激活的新代完成，核对最后摘要、覆盖和合法性后再批准读取。停止读取时撤销 active，停止全部写读时同时终止有效期和写账号权限。

**开关与故障。** 本人域及 admission 已开、ISOLATED 政策明确允许搜索、当前内容和用户均获授权时，使用 `recsys.personal.search.enabled`，同前缀设置 generation、dataset。引擎库需先应用 [搜索证据迁移](../../../recsys-rec-engine/src/main/resources/db/personal-delivery/V004__search_decision.sql)。停用后只回查已交付的历史，不将新查询交给通用问答。所有搜索能力初始关闭。suggestions 打开后每主体每秒至多 8 次联想，交付每秒 4 次，Redis 故障停止签发。联想只传 POST JSON，先查前缀，无可展示结果才查纠错，不自动替换查询，不产生曝光。读取时复核内容、屏蔽、许可、偏好与词典水位。未纳入未经批准的聚合热词。

**候选与证据。** 词法使用统一规范化、连续片段逆文档频率与编辑距离，纠错需本人再次确认。semantic 只允许版本相符的本机编码器和已发布向量，默认相似度门槛 0.64。每路最多 100，按词法 1、语义 0.8、图像 1 与 k=60 计算加权倒数排名融合。权益过滤先于模型，明确年份必须得到同一词条确认。rerank 另传 directory、sha256，读取 [离线合成交叉注意力模型](../../../recsys-offline/train/train_search_pairs.py)。按码点编码，每侧 32 位，超长取头 24、尾 8，最多处理前 32 个合法候选。命中别名使用相应获准文字，头部精确匹配优先。输入输出、动态批次、探针和摘要不符均回到融合序。单路失败记实际回退，双路不可用与合法零命中分开。新查询不补首页热门。查询原文、候选全集不进证据，只有实际交付的物品才有库内通道名次。

### 可复现的词族回放

仅供本机独立训练库，必须已有上述 MovieLens 批次与[已发布的向量](SERVING.md#published-indexes)。先用 [lab.sql](../../../recsys-rec-engine/src/test/resources/search/lab.sql) 建立全新的 search_lab，再在相同 search_path 应用上述两版 search 迁移。词典按范围 local48、代 searchlab1、批准引用 synthetic-lab 和下列批次摘要登记为未启用。JDBC 地址附加 currentSchema=search_lab,public，凭据在进程环境提供。下列目录全部使用绝对路径。审核后开启读取的步骤与批次写入分离。

```sh
export PROBE_DATA_ID=30475b0983e793953d9cc179b3d1898509f5d43bea59a42acb01e19963810bf8
export DICTIONARY_SCOPE=local48 DICTIONARY_APPROVAL=synthetic-lab
export PROBE_VECTOR_SHA256=d85e8601e92e3d6dbe83922b4f79dde1f89f31bad98488d440cec2e6690218ff
python3 scripts/check_local_search.py prepare "$MOVIES_CSV" "$PROBE_DICTIONARY"
# 将 chain、final、queries 核对并分别导出为 PROBE_SEARCH_CHAIN、PROBE_SEARCH_FINAL、PROBE_SEARCH_LABELS
java -jar "$OFFLINE_JAR" --job=title-dictionary --dataset-id="$PROBE_DATA_ID" --generation=searchlab1 \
  --chain-dir="$PROBE_DICTIONARY" --chain-sha256="$PROBE_SEARCH_CHAIN"
# 核对进度、最终摘要及来源后，在独立库激活该代
"$TRAIN_PYTHON" recsys-offline/train/train_search_pairs.py --scope local48 --dataset "$PROBE_DATA_ID" --bundle "$PROBE_PAIR_DIR"
# 将该次清单的独立摘要固定为 PROBE_PAIR_SHA 后运行
mvn -B -DuseFilter=true -pl recsys-rec-engine -am test -Dsurefire.failIfNoSpecifiedTests=false \
  -Dtest=LocalSearchReplayIT,PublishedSearchTest,SearchPipelineTest,SearchFusionTest,PersonalDeliveryPostgresTest,TitleDictionaryPostgresTest,SearchRelevanceScorerTest,SearchExecutionTest
python3 scripts/check_local_search.py summary recsys-rec-engine/target/local-search-replay.json
```

- PROBE_SEARCH_CHAIN 为 `c431bccd71a28bcb91fdae0ac686becf8b1fc8e2d439e868f76b92f7973bc67a`，PROBE_SEARCH_FINAL 为 `9554bbf636c31d7814c99dc9b84027e497623a2198169b5e0a759a8dd30a85af`，PROBE_SEARCH_LABELS 为 `102c8b7856cdb1c4b5d1c99a0e6b24ce8a46f0c24380b23df1e9000f4993ad43`。9,742 件中 9,740 件进入词典，标题超长的 95165、95965 明确排除。78 批、9,772 个词条、466,746 条文档片段。实际离线 JAR 用时 76.132 s，整链重跑 0.799 s。原英文全文与向量仍含全部 9,742 件。
- PROBE_PAIR_SHA 本轮为 `ae0baa6429bd69e2cc6b8f4777888dc05f2c438a0dbb08d6aa608dd2bb1256e9`。合成词族训练 500、独立保留 100，校验同一 ONNX 的 1、4、64 条动态输入，Java 复核探针和错误摘要、错范围拒绝。对照源均为本地。两条拼错的查询保持零命中，纠错须再确认。首轮中一条中文精确译名在外文标题精排中被挤掉，另一条无对应年份被语义误召。改为以实际词条精排、保护头部精确命中，并校验年份后，对相同 79 条重跑。
- 34 条英文全名、4 条英文片段、中文合成标题、繁简或别名、全拼、缩写各 8 条，另有歧义、数字、长尾、拼错、无匹配共 9 条。正例 76 条计算相关性，所有 79 条计算零结果率和延时。英文全名在旧英文与新词法路径均首位正确。三个预期空结果在词法、融合、精排下均为空。原英文和语义单路是裸查询，其余包含本地硬过滤和词典复核。回放使用内存只读内容与固定授权，检索预算放宽以测完整路径，延迟受并发构建影响，不能外推生产。

|路径|NDCG@10|MRR@10|Recall@10|零结果率|P95 / P99 毫秒|
|---|---:|---:|---:|---:|---:|
|原英文|0.5083|0.5066|0.5132|48.10%|19.1 / 43.2|
|新词法|0.9737|0.9737|0.9737|6.33%|183.0 / 448.0|
|本地英文 BGE|0.4820|0.4803|0.4868|48.10%|114.5 / 208.8|
|融合|0.9737|0.9737|0.9737|6.33%|201.3 / 250.5|
|加精排|0.9737|0.9737|0.9737|6.33%|166.3 / 206.7|

按词族配对有放回重采样 2,000 次。相对新词法，语义单路 NDCG 低 50.50%，绝对差的 95% 区间为 −0.6096 至 −0.2969。融合对词法、精排对融合的实测差均为 0，区间也均为 0。样本小、中文词为合成且已用于回归修复，不能据此宣布有业务收益或模型等价。保留显式选择，待经授权的独立盲评和预先确定的英文容忍范围。

<a id="image-lab"></a>

## 41　仅限本地样板的图片路径

需先获准使用独立个人检索和一组测试物品。在隔离单实例用 `python3 scripts/prepare_local_posters.py --scope "$SCOPE" --dataset "$DATASET" --items 1 2 6 10 --catalog-size 9742 --minutes 60 --output "$MANIFEST"` 生成映射，示例编号需与当前演练目录和内容授权一致。清单绑定版本、范围、数量、图案和最多一天许可。图片功能独立设置 `recsys.personal.images.enabled`、manifest 绝对路径和 sha256。清单错误时停止图像能力，文字入口保留。禁止将此模式用于实际图片上传。

索引仅含服务端生成的 2～4 张合成图案，原图和样板使用不同分辨率和布局。启动时逐件验证本地图图首位、四种颜色词范围内的文图首位，检查计划完整性。编码器通过 EmbeddingClient 的本地文本与图片接口提取 16×16 RGB 网格，共 768 维并做 L2 归一，图片相似门槛 0.96，颜色词探针只验同色第一及 0.80 下限。这个空间只用于验证颜色和布局。语义与图像仅合并名次，不可直接比较数值。无图物品仍可通过独立文本通道找到。未验证真实海报和通用图文语义效果。

网关单独开启 `RECSYS_PERSONAL_IMAGES_ENABLED=true` 才允许向 `/api/me/images/{id}` 上传。命令号必须使用规范小写 UUID。网关仅接受无参数的 PNG 和 JPEG 二进制正文，按样图返回值上限再限制到 192 KiB，分块输入同限。联想 POST 与其他本人 PUT 仍限制为 4 KiB JSON。服务端还有以下限制。

每主体每秒最多 3 次提交、2 个在用对象。实例内最多两个并发读取、32 个活动对象、512 个命令，单主体含墓碑最多 32 个。只接受展示过的固定样板字节，先验证类型、大小和白名单，再用内存流读取尺寸，限制 5 MiB、16,000,000 像素与 16,384 单边。不接收原始文件名、外链或压缩传输。默认保留 90 秒，配置 ttl-seconds 为 5～120。只在内存保留向量，原始字节在调用结束时抹除。撤销或到期不再检索，每两秒独立发起一次回收和授权复查。墓碑从原有效期再保留 10 分钟。重启不恢复图片，跨实例请求须等待独立的临时对象方案，不开放多实例试点。已有交付回查只按现有授权显示历史内容。

17 项定向测试通过，覆盖四样板首位、无效或篡改数据、拆分设备和主体、删除先到、计算中撤销、主动清零、限额、同号异文、过期、屏蔽和内容授权、纯图与图文交付和可核对的名次。HTTP 明确输出 JSON，删除后的原交付只读，原引用不可用于新搜索。

<a id="shared-images"></a>

### 41 跨实例样板清理（独占库）

默认仍为上面的单机模式。独占演练库应用 recsys-rec-engine 的 db/personal-images/V001__temporary.sql，所有实例采用相同范围、清单与有效期后可单独打开 recsys.personal.images.shared。主源只记录作用域内主体和会话引用、命令、随机检索号、样板摘要及过期时间。按数据库时钟和部署范围限额核验，跨实例按样板重新计算，向量立即清零。每次候选读取及交付前复查。回收把样板和版本摘要清空，十分钟后清除墓碑。断库拒绝请求，不降级回本机。关闭前先停止新增、清空在途并核对墓碑留存到期。样板元数据可能进入数据库日志及备份，仅限可整体销毁的独占环境。未准入真实图片或跨地域复制。

PersonalDeliveryPostgresTest 使用两个服务对象、同一真实 PostgreSQL，验证跨实例读取、先删后到、检索中删除、到期和撤权。尚未验证跨宿主网络故障与正式清理时限。

<a id="remaining-37"></a>

## 37　完播校准退化的修复设计

[第一批顺序](PLAN.md#batch-1) · [原实验和复现命令](#objectives) · [质量规则](QUALITY.md#remaining-33)

**问题和目标。** `90c17fa6` 的 [训练器](../../../recsys-offline/train/train_objectives.py) 对五列共同拟合斜率、截距，并将拟合结果全部写入模型。已观察到隔离完播 ECE 由约 0.038 升至 0.109。这里的 600 条留出是总行数，只有实测播放且有时长的子集能算完播。小样本、分布变化、极端分箱、标签或实现错误需要分开检验。目标是可复算、能拒绝退化制品；不以改权重掩盖校准误差，不以合成样本宣称业务收益。

### 数据与实验顺序

1. **冻结基准。** 用 `scripts/check_local_objectives.py` 的种子 327 复现旧版，归档代码、依赖版本、五维顺序、三个输入摘要、各分区时间边界、剔除数、各头有效样本和正负数。锁定 `train/calibrate/test=1200/600/600` 的原夹具仅作回归。先比对 [ObjectiveSamplesJob](../../../recsys-offline/src/main/java/com/recsys/offline/ObjectiveSamplesJob.java) 与 Python 掩码，确认同号重投、重叠区间、未点击、未测收藏、未知时长、恰好完播、跨窗都按原定义处理。逐头复算未校准 logits、分箱、校准参数和温度，先定位标签、数值或样本分布差异。
2. **增加内部选型窗。** 旧 `Row` 不含曝光时刻，不能按文件行号假定时间有序。新增样本 schema 2，在 `Targets` 加 `fitUntil`，满足 `start < trainUntil < fitUntil < calibrateUntil < end`。由 Java 按可见时刻划入 `train/calibration_fit/calibration_select/test`，归因结束恰好在边界可留，跨界行剔除，分别留计数。样本不导出用户号。原 600 校准区间按时间前后各半作为隔离初值，真实行数按有效掩码另计。旧 schema 1 仍走原拟合，只做历史复现。
3. **先定规则再开留出。** 新增独立合成复核集，由试验计划预先固定新种子、窗口、预期退化样例和评估策略摘要。曾读过的 327 留出仅作回归。训练只读 train，选型函数只能接收 fit 和 select 的固定 logits、标签及掩码，不传 test。冻结每头所选参数、选择理由和摘要，再运行独立评估。评估不通过仅阻止候选发布；不得在同一留出上挑第二名、逐头换回再宣称通过。修改规则须另开新试验和未使用的留出集。

### 候选方法与判据

保持现有 MMoE 专家、门控、损失掩码、随机种子、训练轮数和权重 [0.45,0.25,0.15,0.15]。先冻结网络，按头选择 `sigmoid(a*z+b)`，`z` 为原始 logit。单调正斜率方便验证排序及导出。分段等距回归在少量有效完播样本上可能产生大片并列，首轮不采用。

|方法|拟合和选择|
|---|---|
|IDENTITY|固定 `a=1,b=0`，是每头必跑的基准和选型失败时的保守选择|
|TEMPERATURE|`b=0`，拟合 `a=1/T`，限制到 [0.25,4]。仅调整置信程度|
|AFFINE|按头拟合 `a∈[0.25,4], b∈[-4,4]`，复用 v1 的优化器初值、100 步与 0.025 学习率，加入 `0.005*((a-1)²+b²)` 惩罚。v1 联合拟合作为单独对照保留|

- 为便于复跑，二元头拟合最小化带掩码的平均 BCE，温度使用与 AFFINE 相同的斜率惩罚与优化设置。`watched` 为连续比例，本轮固定恒等，比较 MSE/MAE，禁用分类 AUC 结论。`completed` 仅在 `play=1` 且时长可核实时参与；`favorite` 与 `play` 都以点击为条件。二元头 fit、select 各至少 30 个有效标签且每类至少 5 个才拟合新参数，否则保留恒等并标 `INSUFFICIENT`。这些是合成测试门槛，不替代 Q4。
- 对同一有效样本计算 `Brier=mean((p-y)²)`；ECE 用原 10 个等宽箱、左闭右开、1 归最后箱，`Σ |Σ箱内(p-y)| / n`。同时记录每箱 n、均值和真实比例。无标签返回 n=0 和空指标，单类 AUC 为空。组内覆盖率分母为该组总行数，跨组不相加。保留 all、cold/warm、SHORT/MID/LONG/UNKNOWN，另记录每个条件头有效分母。
- 选型窗内，候选 ECE、Brier 均不得劣于恒等，且至少一项严格改善。符合者按 Brier、ECE、参数数目从小到大排序，数值差 ≤1e-8 视为平局，最终优先恒等。非有限结果拒绝。锁定后不在合并分区重新拟合。保留恒等只说明未采用变换。
- 留出逐头复核。二元头要求样本和两类数量满足同一门槛，ECE、Brier 不高于原始值加 1e-8，AUC 不低于原始值减 1e-6。有效分层达到上述样本门槛时也检查 ECE 和 Brier，稀疏分层标证据不足。连续头要求 MSE 不退化。另按原公式重放最终分数、资格、类别上限和疲劳项。任一必需头失败、缺证明或分数异常时 33 阻断五目标版本；不改变旧模型。样本少时只保留诊断报告，不能以默认通过代替置信证据。

### 文件、制品和回退

1. `ObjectiveSamplesJob.java` 和 `ObjectiveSamplesJobTest.java` 先加版本解析、四窗边界和跨窗反例。`train/train_objectives.py` 将 `fit` 拆分为网络训练、逐头拟合、选择、独立评价与导出。新增 `train/test_train_objectives.py`，`scripts/check_local_objectives.py` 增加显式 v2 模式和不同合成种子。旧命令保留。对同一 train/fit/select 替换 test 标签，必须得到完全相同的选择、网络参数和探针输出。
2. `objectives.json` 版本 2 绑定 `calibration=conditional-logit-v2`、策略摘要、选择结果摘要及原有样本、目标、报告和模型摘要。`evaluation.json` 保持 `DIAGNOSTIC_ONLY`，增加 `selection[head]={method,nFit,nSelect,a,b,reason}`、分箱、按头准入和拒绝原因。控制在现有 256 KiB 内，超限分离受控附件并固定摘要。选择阶段输出的摘要按固定头顺序和数值格式复算。报告与制品分别写入新私有目录，失败只留诊断证据，不登记为可用。
3. `recsys-rank` 的 `MultiObjectivePolicy` 和 [ObjectiveModel.open](../../../recsys-rank/src/main/java/com/recsys/rank/ObjectiveModel.java) 先加严格版本分派，旧版只认 v1，新版逐项核对摘要、五头顺序、区间、样本量、准入结果与实际探针。禁止仅把字符串改成 v1 绕过。ONNX 保留 `dense[N,5] → conditional[N,5]`，参数写进图内，只校准一次。`ObjectivePilot` 继续绑定 scope、特征代、审批与实验，禁止正式来源。
4. 沿用[双端复现](#objectives)的隔离命令，加测 `N=1,3,7` 和完整留出、缺头、乱序、错误版本、NaN、单类、样本稀疏、极端 logits、恰好在分箱边界、校准明显退化的输入。Python、ONNX Runtime 和 JVM 三个固定向量各头绝对差 <2e-6，核对每项贡献。回退时撤销候选引用，切回上一完整组合或关闭试验回原融合；不修改历史交付得分。验收分别给出“保护生效”“候选通过”“效果改善”三项结论，允许没有可晋级候选。
