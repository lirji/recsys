# 会话、中文搜索、联想、混合检索与样图

[执行顺序](README.md) · [隔离规则](LAB.md) · [页面与接口](BROWSER.md#flows)

<a id="item-35"></a>
## 35　会话信号至实际排名

**起点与改动。** [原会话用例](../PRODUCT.md#session-pilot)已有真实流式检查点，现有浏览器登录未签发 sid。扩 `scripts/batch2_personal.py`，新增 `recsys-rec-engine` 同包 `SessionRankingIT.java`。复用 `SessionEventService`、`SessionProjectionJob`、`SessionInterestClient`、`SessionInterestScorer`、`VerifiedNaturalDeliveryService` 和 `SessionExpiry`。既有 [身份绑定](../PRODUCT.md#personal-principal) 与硬屏蔽是前置。

1. `device`　先跑无 sid 的真实回调，确认普通 FEED 可用、会话拒绝。正例使用确能签出受信 sid 且符合现有客户端和网关校验的隔离身份端。先检查声明是否存在，仅记布尔值。锁定 Casdoor 不提供时仍跑服务层双设备与无 sid 浏览器反例，有 sid 浏览器子项标 BLOCKED，禁止用前端随机 ID、改 JWT 或注入请求头补证。
2. 叠加行为 personal-receipt/V002 和引擎 personal-delivery/V002。两端开启 `recsys.personal.sessions-enabled`，行为端配 engine-url、session-ingest、relay 和 receipts，引擎配 behavior-url，授权需同时 measure 与 sessions。先关 session-gain。按原手册另起 streaming 会话进程 `--sessions=true`，指定 scope、source-id、独立 checkpoint-dir 和专用 Kafka、Redis。source-id 取本人客户端来源引用，不能拿 22 的行为源 UUID 顶替。主题为 `personal-session-v1.me-ISOLATED-<scope>`。
3. `gain`　同一登录开会话，取下一批 FEED 带 sessionRef，完成合格可见和点击、聚焦停留、合法进度。由 2 台设备分别执行类目 A→B 和 B→A。用同一候选、原始分数、时间与偏好，分别取增益关、投影缺失、空投影、同步投影四组。核 session_usage 的 OFF、MISSING、EMPTY、ACTIVE 和代次。运行中另一台更新时旧代不得套到新交付。浏览器缺少的信号种类通过授权 API 测，单列来源。
4. 独立重算最近 20 个不同物品的 `w=(点击指示+min(1,停留秒/15)+min(1,播放秒/30))·2^(−年龄秒/120)`，同类求和 S，`新分=原分+|原分|×min(0.15,0.15×S/max(3,总权重))`。例如刚点击一次，原分 0.8 → 0.84，120 秒后 0.82。零分仍为零。逐项比较未舍入分与顺序，构造能跨过相邻物品的候选，避免只检查 ACTIVE。真实页面另按前后各 10 批记录 Top10 类目覆盖、首类占比、替换项与屏蔽漏出。
5. `close`　测重复序号、同序异文、重叠停留、隐藏页、倒退播放、乱序 120 秒边界、200 条上限、单条 60 秒、闲置 5 分钟与绝对 30 分钟。撤销、退出、切设备、关闭后恢复旧检查点。检查只保留关闭标记至原绝对截止，迟到旧快照不得重建兴趣，已发和未决按原保留政策分开清理。

**验收与回退。** 输出 `session-deltas.json`，设备泄漏 0、失权交付 0、重复事件不刷新活跃期，离线受控分数绝对差 ≤1e-9，实际运行按记录的计算时间比较。无新鲜投影时不加分。先关增益再关受理，保留查回、关闭、过期、发送和清理。回归 `recsys-behavior,recsys-rec-engine,recsys-streaming / PersonalSessionPostgresTest,SessionInterestScorerTest,PersonalDeliveryPostgresTest,SessionProjectionTest`。正式跨设备与多样性目标由 Q7 决定。

<a id="item-38"></a>
## 38　词典版本与独立中文评测集

**起点与改动。** [原 79 例](../PRODUCT.md#search-lab) 已用于修正精排与年份误召，保留作回归。`scripts/check_local_search.py` 的固定摘要不改。新增 `scripts/batch2_search.py` 和 `scripts/test_batch2_search.py` 管理独立词族、防泄漏和评测，新增 `recsys-rec-engine` 的 `SearchHoldoutIT.java` 复用 `LocalSearchReplayIT` 的读取装配。词典写入用 `TitleDictionaryJob`、`TitleDictionary`，词法用 `SearchRelevanceScorer` 与 `SearchPipeline`。

**数据与盲评。** 分别报告旧回归、独立合成留出和获准人工盲评的结果。后两份各自冻结，不把模型输出当真值。合成留出建议 8 组各 40 条，共 320，覆盖简体整词、繁简与别名、全拼、首字母、同音歧义、年份与数字、英文全名或片段、长尾。另加 40 条预期无结果，包括拼错、年份不符和无匹配。词族不足时列实际覆盖，禁止复制凑数。对照 79 条、训练词表和调参历史去重。同一片名及别名、译名、拼音和近似变体作为一个族，不能跨训练和盲评。检索目录允许包含目标条目，留出的是评测意图与答案。

|受限输入|必填与规则|
|---|---|
|queries.jsonl|queryId、familyId、组、查询词、意图、正例或预期空、语言、目录/词典版本、许可引用。只在受限本机目录存合成或获准明文|
|judgments.jsonl|queryId、itemId、grade、judgmentVersion、标注来源、裁决状态。0 无关、1 弱相关、2 相关、3 精确。合成集用已知全量集合。人工池合并各臂前 20 与已知目标，去重、随机打乱、隐藏来源与分数，双人独立标注，分歧由第三方裁决|
|freeze.json|生成器提交、目录摘要、分组清单、各文件摘要、切分及排除原因、预注册指标、容忍范围和算法版本。测评者与调参者分离，启封后任何调参须换新留出集|

`dictionary`　在干净内容库执行 search/V001、V002，建立未激活新代，固定 scope、dataset、generation、批准引用、title-grams-v1 和起始摘要。按 [现有命令](../PRODUCT.md#search-lab) 先全量链再单批增量。测试 500/501 件、单件 32/33 词、重复相同批、同号异文、跳 revision、错前摘要、写到一半退出、删除再到旧批。完整核对内容与摘要后才开读，旧代保留。发布前后按相同主体复测标题、许可变化、被删词、中文空白、全半角和精确年份。

`holdout`　每个意图在固定授权与硬过滤下运行旧英文和新词法。正例算 NDCG@10（增益 2^grade−1，折损 log₂(rank+1)）、MRR@10（首个 grade≥2 的倒数）、Recall@10（前十个不同相关项/合格相关项）。零理想增益单列，已知应有正例却无有效标注为阻断。所有查询另报零结果率、预期空误召、超时、错误和延迟。请求失败不算合法空，正例失败在全口径按零贡献计，另列成功子集。人工池不完整时标“池内召回”，不声称全库召回。

**验收与回退。** 输出 `split-audit.json`、`dictionary-diff.json`、`quality-by-group.csv`。跨集泄漏 0，精确唯一可用标题首位正确，删除与屏蔽漏出 0，确定性无匹配误召 0。人工结果如实报告退化与不确定性，缺 Q1/Q7 或双人盲评不能晋级。退旧代前确认旧代同样满足删除高水位与权益，否则停读。回归 `recsys-content,recsys-query,recsys-offline / TitleDictionaryPostgresTest,SearchRelevanceScorerTest,TitleDictionaryJobTest`。

<a id="search-setup"></a>
### 08 混合组和 39、40、41 共用的本人搜索准备

1. 在 38 完成词典发布后，沿用 [15 的隔离交付与身份](INTEGRATION.md#item-15)。在引擎库核对 personal-delivery/V001，再装 [V004 搜索记录](../../../../recsys-rec-engine/src/main/resources/db/personal-delivery/V004__search_decision.sql)。同库已装只核摘要和列约束。会话或多目标另按各自迁移启用，基础词法不依赖它们。
2. V001 默认禁止搜索。按同一 scope 与 source 登记唯一有效、未撤销、`traffic=ISOLATED` 且 `allow_search=true` 的新政策版本。开启本人域、admission 和 `recsys.personal.search.enabled`，同前缀指定 generation 与 dataset，关闭 verified、semantic、rerank 与图片。39 再开 suggestions。检查搜索授权、词典有效期和内容许可。
3. 有权用户用已知可返回的词主动提交一次 SEARCH，核对交付、`search_attempt` 一行、lexical=OK、版本摘要及每件下发物品的 `search_rank`。同号重放不增行。另用禁止搜索的策略发新请求，拒绝且不产生交付。预检不计入压测或质量分母。缺任一条件时只阻断依赖本人搜索的场景，08 的纯推荐仍可执行。

<a id="item-39"></a>
## 39　联想、纠错与空结果恢复

**起点与改动。** 复用 `scripts/batch2_search.py` 编排，扩 `SearchPipelineTest`、`PersonalDeliveryPostgresTest` 及 [本人搜索用例](BROWSER.md#flows)，核对 `PersonalSearchController`、`PersonalSearchService.suggest`、`SuggestionService`、`SearchSuggest.tsx`。按[共用准备](#search-setup)通过预检后启用 suggestions 及对应前端键。

1. `suggest`　POST `/api/me/suggestions` 接收 prefix（≤64）、locale（页面 zh）、limit（1～10，页面 6），返回 suggestions[{text,kind}] 与 dictionaryVersion。每组用 38 的合成词取前缀，另测空白、超长、前缀无可见结果且长度 2/3、歧义及拼写错误。先查可联想词，只有无合格前缀且长度至少 3 才查纠错。过滤重复词、过期标题、未授权、已屏蔽、私有记录。响应前再次核用户、词典代和内容许可。
2. `ime`　按 [页面步骤](BROWSER.md#flows) 测拼音组合、键盘选择、旧请求迟到、撤回、失焦、返回与换人。建议仅填词，主动提交才发 SEARCH 交付。预期空结果应保留原词和修改入口，无首页热门补位。错误时区分无结果、服务故障、限额和失权。统计纠错首个有效建议排名、确认后恢复相关结果的查询数/可纠错查询数、误改和交付数。
3. `race`　查询中切词典、撤内容、更新偏好，验证旧结果被拒绝或丢弃。用同主体同一限额窗测第 8/9 次联想与第 4/5 次交付，独立测 Redis 不可用、450 ms 联想任务超时、SUGGEST 两槽占满，重新可用后重试。跨秒重做并注明无效窗口，不能把跨窗成功当突破限流。

**验收与回退。** 无主动提交时交付、曝光、点击增量 0。不可见词泄漏、自动纠错提交、旧响应覆盖新输入均为 0。输出 `suggestions.json`，只存用例号与计数。仅关闭联想功能，保留主动文本搜索及受权历史，复测无联想的旧客户端。

<a id="item-40"></a>
## 40　统一过滤下的混合检索和精排消融

**起点与改动。** 原回放放宽预算，英文与向量裸查询没有同等过滤。扩 `SearchHoldoutIT` 和 `scripts/batch2_search.py`，复用 `SearchExecution`、`SearchFusion`、`SearchPipeline`、`PersonalSearchService`、`train_search_pairs.py`。复用[本人搜索准备](#search-setup)，确认向量、词典、索引、特征和模型在同一数据与权限版本。先跑原 79 条，再运行 38 的冻结留出。

1. `ablation`　旧英文、现词法、独立语义、词法+语义、融合+精排五臂。纯语义与旧英文在测试读取层抽取，重用相同授权过滤和年份约束，不改线上策略。固定用户、许可、数据集和各路上限，按词族轮换臂次序，冷暖分报。每条都记录预期与实际运行路、头部名次、版本、耗时、拒绝和回退。未命中模型不能算精排臂实际覆盖。
2. 词法、语义各至多 100，语义使用同版编码器与 0.64 默认门槛。各路按首次出现去重编号，从 1 开始，算 `1/(60+r词)+0.8/(60+r义)`，图文另加 `1/(60+r图)`，缺路贡献 0，同分物品号小者优先。合并后先过许可、偏好、实际内容与明确年份，再把前 min(32,有效数) 项送精排。超过 32 码点按既有头 24 尾 8，精确词条受保护，同分保持融合顺序，尾段不重排。版本错、非有限、错维度、分数缺项回融合。
3. `budget`　主组沿用生产代码 `Policy(weights,700,500,75)` 毫秒（总预算、检索、精排），与端到端请求耗时分列。每路并发上限按当前池，词法/语义 2、视觉/精排 1，无队列。慢调用超时后核实际占用直至退出。故障组使某一路超时、两路都失败、年份词法失效、索引错版及精排输出损坏。能降级的只用健康路径，明确年份不能在缺少词法核对时放行，全部不可用不得显示合法零结果。
4. `compare`　按 38 计分，主比较融合相对词法、精排相对融合，按词族配对有放回抽样 2,000 次，固定种子，报告差值和 2.5/97.5 分位、分组样本、零结果、真实模型覆盖、P95/P99、拒绝和故障回退。分别报完整请求与成功运行子集。多组探索不宣称显著提升，区间含 0 不等于等价。

**验收与回退。** `arms.jsonl`、`paired-deltas.csv`。黄金输入名次与独立计算一致，过滤泄漏 0、应回退场景全可识别。收益与英文退化容忍值缺失保持未判，保留原默认。依次撤 rerank、semantic，退回受权词法。回归 `recsys-recall,recsys-rec-engine / PublishedSearchTest,SearchPipelineTest,SearchFusionTest,SearchExecutionTest,PersonalDeliveryPostgresTest`，实包按 [原词族命令](../PRODUCT.md#search-lab)。

<a id="item-41"></a>
## 41　样图跨进程、故障和到期清理

**起点与改动。** [共享样图](../PRODUCT.md#shared-images) 已有共库两个服务对象。本批新增 `scripts/batch2_images.py`，使用两个独立 JVM、各自端口和故障域。复用 `PersonalImageController`、`ImageQueryService`、`SharedImageCommands`、`ImageCommandMapper.xml`。仅允许 [本地清单](../PRODUCT.md#image-lab) 的 2～4 张合成图案。现有 16×16 RGB、768 维归一空间只测颜色与布局，通用图片语义、真实上传及外部推理不在本批。

1. `cross-node`　执行 `prepare_local_posters.py` 生成新清单，固定 scope、dataset、pin、获准物品、有效期。新库装 personal-images/V001，两实例同版 `recsys.personal.images.enabled=true`、`shared=true`，网关开 RECSYS_PERSONAL_IMAGES_ENABLED。分别核单机和共享模式，单机不要求跨节点成功。A PUT，B GET 与纯图/图文检索。用进程日志确认实际路由，禁止粘性会话制造假阳性。每样图轮换起点，同图首位与四颜色探针按既有 0.96/0.80 门槛核验，图文只合并排名。
2. `delete`　A 断网，B DELETE，再启 A，原号重试在墓碑存续期不得复活。另跑删除先到、计算中撤权、候选后删除、不同主体、错清单、数据库中断及重启。断库拒绝，不能回本机。原历史仅按当前权限回查，旧 imageRef 永远不得用于新检索。检查删除/过期后样板和版本摘要清空，按数据库时钟在 expiresMs+600000 后核墓碑清除，记录清理任务实际滞后。至少一轮实钟覆盖完整保留周期，超时预算独立于浏览器。
3. `limits`　覆盖 192 KiB 网关边界、分块、类型、篡改、压缩、URL、multipart 和文件名拒绝。正常只用示例字节。TTL 5、90、120 秒及区间外，主体每秒 3 次、2 个活动、含墓碑 32 条，范围 32 个活动和 512 条命令的两侧边界分库测。并发争最后名额、删除与新建交错，核实配额无穿透且已存在记录可清理。
4. 断开读库时纯文字功能按其独立依赖判定。仅停图像能力应能继续文字检索。核日志、浏览器历史及缓存无原图或可复用图片引用。备份后撤权和删除再恢复交给 [13](RECOVERY.md#item-13)，复删前禁止读。

**验收与回退。** 输出 `image-lifecycle.json`，列创建、跨实例可读、撤权、不可读、清摘要、清墓碑六个时间点。无失权复活、无跨主体泄漏、无引用续期。先停新增，保留删除与回收至所有在途和墓碑核清，再关共享，不能直接切为单机绕过限制。回归 `recsys-rec-engine / ImageQueryServiceTest,PersonalDeliveryPostgresTest`，先于真实跨进程运行。
