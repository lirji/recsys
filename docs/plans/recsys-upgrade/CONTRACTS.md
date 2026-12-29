# 接口、事件、数据与迁移契约

[实施方案](PLAN.md) · [决策](DECISIONS.md) · [控制台](CONSOLE.md) · [验证](VERIFICATION.md)

本页将**已存在的接口**与**拟新增契约**分开。新增名称、数值上限和状态是用于评审、实现与测试的初始设计，不代表线上可用。版本冻结时同步 HTTP 定义、Java DTO、前端解码、数据库约束与跨语言样例。既有协议按原路径、字段、成功码、权限与回执语义运行。

## 1　责任、寻址与兼容

|调用与责任|已有位置|实施边界|
|---|---|---|
|网关与应用安全|[动态路由](../../../recsys-gateway/src/main/resources/application.yml)、[静态路由](../../../recsys-gateway/src/main/resources/application-static.yml)、GatewaySecurityConfig、ConsoleRoutes、ResourceAccess|新增路径同步动态、静态和 ratelimit 配置。具体路径优先于通配。网关校验身份、限额和正文，业务端重验对象和动作。旧公开清单不扩容|
|个人与调试|`recsys-rec-engine` 编排，user/content 对各自权威负责，behavior 接收行为|拟增 `/api/debug/**` 与 `/api/me/**` 到引擎，`/api/me/receipts/**` 和 `/api/me/session-events/**` 优先路由行为服务。管理、本人、广告主服务器的身份不可互换。关闭安全的部署不得开放这些受限能力|
|运营与实验|`recsys-console` 的 I1～I4、报表与 `recsys-rec-engine` 实验权威|管理页默认 ADMIN 加动作权。任务、注册、诊断走受限 console 接口。执行器仅领取已持久受理的白名单指令。实验命令仍在引擎，报告在离线端冻结|
|广告、转化与资金|`recsys-advertiser` 管理目录，adDb 负责已绑定的报价、预占、账本与外部事件去重|广告主路径逐对象核权。新增 `/api/partners/**` 只给独立验证的服务器身份，经 advertiser 转发，不复用页面令牌。独立 ad-serving 和进程内适配器遵守同一事务语义|
|离线与流式|`recsys-offline` 作业，`recsys-streaming` 的可靠窗口|不在 Web 请求内训练、回填或恢复。版本化 manifest 和批准的投影连接在线与离线。作业身份与在线读权限分开|

**已有接口。** [I1～I6 的 17 个操作](../console-renewal/INTERFACES.md#按端点查缺口) 配合 [实施结果](../console-renewal/BACKEND_RESULT.md) 阅读，覆盖 17、19、20、21。10～13 沿用 [CVR](../runtime-correctness/CVR_RESULT.md)、[统计和恢复](../runtime-correctness/S24_S25_RESULT.md)。`/api/sandbox/*-deliveries`、`/api/sandbox/*-impressions`、click-receipts、点击与转化结算查询及 `/api/advertiser/{id}/sandbox-*` 仍按 [C02～C14](../../design/enterprise-reliability/CONTRACTS.md) 运行。新实验来源、个人产品与正式收费不得仅通过更名复用沙箱授权。

## 2　新增协议共用规则

- 范围与 actor 只取可信上下文，路径 ID 与服务端权威归属一致。安全关闭、未登记或授权结果不确定时拒绝相关新操作。外部 ID、64 位数字、版本、金额和累计量在 JSON 中传字符串。时刻为 UTC 带 Z 的 ISO 字符串，统计区间左闭右开；既有毫秒字段保留原单位。分页建议 `cursor + limit`，默认 20、上限 100，返回 `items,nextCursor,asOf,coverage`。游标绑定范围、主体、筛选、稳定次序和截点，过期或不匹配回首批重新授权。无可靠总数时不返回 total。
- 下表 `{c}` 为调用方在显式确认时生成并保留的 UUID；对应的 `PUT` 命令都支持同路径 `GET` 回查，`POST` 只用于无业务写的查询或原有协议。修改已有对象携带 `expectedVersion`，创建按初始版本 0。由业务所有者在本地事务写唯一 (scope,owner,kind,commandId)、认证主体、规范化请求摘要、资源、状态、版本与结果引用。先核权再查重，已受理同义请求返回原回执，异义冲突。资金和订单另设业务唯一键。
- 通用回执 `{commandId,resourceId,state,version,updatedAt,resultRef?,reasonCode?}`。同步完成 200，已可靠受理 202。状态 ACCEPTED → RUNNING → SUCCEEDED / REJECTED，需续办时 PAUSED，分步记录单列。客户端 UNKNOWN 只表示没收到可信终态，404 在提交后也不能证明从未执行。刷新后从各域经授权的 `GET <命令集合>?resourceId&state&cursor` 恢复，首次提交无资源号按主体和命令类型查。停新命令时保留旧回查。
- 400 输入错误，401 登录失效，403 无动作权限，404 无可见记录，409 版本或意图冲突，413 超限，429 限流，503 依赖或结果未知。沿用 [ApiError 与错误目录](../../14-错误码与故障处理.md)。新码先改 `contracts/errors.json` 再生成两端，响应和日志不回显输入或内部异常。受权响应 `Cache-Control: no-store`。浏览器不自动重发写，受权查询可有限重试。
- 原有 [proto](../../../recsys-proto/src/main/proto) 仅追加可选字段或独立服务，不复用字段号。客户端先支持新枚举未知值，依赖新语义的写遇旧服务必须停止。发布顺序为可兼容接收方、读取方、发送方、最后开启新语义。旧历史缺字段显示未知。

<a id="bundle"></a>

## 3　制品与数据版本 · 01～06、09～12、28、33、46～47

以下为新增发布清单的结构示例，示意值不可当作批准清单。现有 DFM manifest、R9 schema 与模型自身 schema 作为引用文件原样校验。

```json
{
  "schemaVersion": 1,
  "scope": "isolated",
  "bundleId": "rank-b17",
  "host": "rec-engine",
  "datasetId": "fixture-d4",
  "featureVersion": "dense-v5",
  "vectorVersion": "vectors-v3",
  "codeRevision": "example-revision",
  "strategies": [
    {
      "code": "onnx",
      "required": true,
      "files": [
        {"path": "model/model.onnx", "sha256": "<loaded-byte-digest>"},
        {"path": "model/feature_order.json", "sha256": "<feature-order-digest>"}
      ],
      "probeRef": "probe-onnx-2"
    }
  ]
}
```

发布方另给受控清单摘要，不能接受包内部自报来源。文件路径只允许包内规范相对路径，拒绝重复键、缺件、摘要与实际字节不符。按模型类型校验 ONNX 输入名、dtype、维度、词表、输出范围与业务测例。版本目录不可原地覆盖，发布指针按旧版本条件更新。请求捕获 `bundleId,featureVersion,vectorVersion,experimentVersion,feedbackPolicyVersion`，途中不重新取“最新”。运行注册只暴露逻辑版本、状态、探针结果和时间，不暴露物理路径与密钥。发布失败不把历史预测归到新版本。

|提议接口|请求|成功结果与约束|
|---|---|---|
|GET `/api/console/readiness`|scope 取身份，可筛 host、strategy、asOf|每实例 expected、loaded、ready、probe、reason、coverage、lastSuccess。过期信号单列|
|POST `/api/debug/decisions`|userId、scene、size、可选 query、mode、A/B 各自的 rank、rerank、channels|batchId、inputRevision、candidateDigest、sides[]、comparable、blockers。mode=RANK 固定候选，RECALL 独立候选，ADS/FEED 只纯计算。最多对比 A、B 两组，每组返回状态、requested、served、reason、artifact、stages、items、latencyMs|
|GET `/api/console/jobs` 和 `/jobs/{runId}`（下同省略相同前缀）|pipeline、window、state、cursor 或运行号|runId、inputDigest、state、steps、attempts、checkpointRef、failureCode|
|PUT `/api/console/job-commands/{c}`|action=VALIDATE/RUN/RESUME/CANCEL、pipeline、datasetId、window、runId?、expectedVersion|回执引用运行号。只允许授权计划及固定参数，禁止任意命令、路径或 SQL|
|GET `/api/console/models`、`/features` 及各自 `/{id}/versions/{v}`|类型、状态、版本、cursor|schema、owners、dependencies、coverage、probes、consumers、allowedActions，按权隐藏样本|
|PUT `/api/console/model-commands/{c}` 或 `/feature-commands/{c}`|resourceId、targetVersion、expectedVersion、action、scopeRef、approvalRef?、policyRef|回执。登记、校验、批准、发布、退回分别核权；请求不得指定本地文件地址|
|POST `/api/console/diagnosis/answers`|recordRef、from、to、question，建议 500 字以内|facts[]、hypotheses[]、gaps[]、evidence[{ref,observedAt}]、mode。引用再次核权，禁止返回原始日志和工具指令|

<a id="exposure"></a>

## 4　来源、实验与事件 · 12～16、20～23、26～30

|来源|允许的用途|禁止混入的结果|
|---|---|---|
|SYNTHETIC、DIAGNOSTIC|隔离样本、对比和数值复算。现有 ab-evidence 不接受 DIAGNOSTIC，须独立展示|正式曝光、训练、收费及真实收益|
|LEGACY_DELIVERY|旧交付、旧归因和历史报表|正式可见曝光及收费依据|
|SANDBOX|已冻结的受控资格、模拟资金和回执|正式预算、真实支付、真实增量收益|
|拟增 VERIFIED_VISIBLE|已批准的真实来源、有效资格、已接收可见回执、有完整窗口和归属证明的正式分析|未获批的采集、外部渠道和任意自动放量|

**受信来源。** 服务端按发布身份、入口、环境范围与政策选择来源。终端提交的来源、角色、价格、分桶与发生时间均不能替代权威记录。正式自然流量先由 [30b](QUALITY.md#item-30) 的受权试点客户端按下节交付/回执协议接入，无须先完整实现 34～41。单独登记其版本、可见阈值、归因和保留政策。新正式业务不能读入旧沙箱凭证。可见记录证明符合测量规则，不证明人的注意力。

**持久化与统计。** 引擎保存 `delivery_snapshot(scope,subjectRef,operationId,deliveryId,itemId,categoryRef,position,exposureId,receiptRef,arm,experimentVersion,requested,served,reason,artifact,policyVersion,source,issuedAt,expiresAt)`，范围内 exposureId、receiptRef 各自唯一，交付槽位唯一。subjectRef 是受限主体引用，categoryRef 冻结交付时类目，缺失时不允许据此创建类目规则。一个交付批次只使用一个测量策略版本。行为服务保存一份资格对应一个 accepted visible 事实，原回执号唯一，点击按曝光号去重。按受控引用和事件号连接，禁止按最近一次物品曝光推测正式关联。先到点击暂存至可以核验或到授权期限。按曝光窗口与允许迟到水位冻结分母，比较来源端合格去重数、导出数、有效关联、缺口和剔除原因。缺失执行证据不能删掉对应用户以改善分数。绑定完整数据摘要和来源证明，重算用新 runId。原 `rank_delivery_evidence` 只供隔离诊断。

**可靠事件。** 保留 C15～C19 的既有格式。新域事件的最低字段为 `schemaVersion,eventId,sourceId,scope,aggregateType,aggregateId,version,occurredAt,causationId,payload`。按对象分区，命令与 Outbox 同事务，原号重发，消费方在效果事务内登记 Inbox(eventId,digest) 并提交后确认。同号异义隔离，完整快照按版本防倒退，增量遇缺号先停该对象补洞。删除墓碑和撤销优先，保留覆盖重放期限。Redis 投影用版本和摘要原子写及可恢复检查点，不声称与 Kafka 跨库原子。毒消息隔离需记录分区、位置、影响和重放审计，不静默跳过。

<a id="personal"></a>

## 5　本人、搜索与会话 · 15、30、34～41

`/api/me` 由服务端依可信 issuer、组织和登录主体解出唯一内部用户。输入出现 userId/actor 或越权资源时拒绝。未经审批时整域不开放。下表只列后缀。交付、回执、会话与偏好命令 PUT 均可按原路径 GET 当前已授权视图；同号重放不触发新增曝光、搜索或收费。

|方法与后缀|请求|结果及校验|
|---|---|---|
|PUT `/deliveries/{c}`|scene=FEED/SEARCH/RELATED、size、query?、anchorRef?、imageRef?、sessionRef?|operationId、deliveryId、policyVersion、items[{itemId,position,exposureId,receiptRef,reasonRef?}]、expiresAt、degraded、emptyReason?。按来源批准的场景开放，旧内容受最新权限与屏蔽约束|
|PUT `/receipts/{c}`|kind=VISIBLE/CLICK、receiptRef、exposureId、policyVersion、可见证据或点击动作|回执与 qualified、reasonCode。按原交付返回的 policyVersion 提交，服务端核对资格所绑定的版本、主体、交付窗口和事件唯一性。版本不符返回 409，不写有效行为或正式曝光|
|GET `/preferences`，PUT `/preference-commands/{c}`|读取 cursor。修改传 kind、deliveryId、itemId、expectedVersion；REVOKE 传 ruleId|规则、作用范围、expiry、revision 或命令回执。目标来自本次有权交付，结果未知按 `GET /api/me/preference-commands/{c}` 回查，成功后重读偏好版本|
|PUT `/sessions/{c}`，PUT `/session-events/{c}`|会话传 action=OPEN/CLOSE、sessionRef?；事件传 sessionRef、seq、deliveryId、itemId、kind、occurredAt、durationMs|服务端签发会话引用及截止时间。事件按会话、序号和意图去重，过期拒收，隐藏期间不计时|
|GET `/deliveries/{id}/reasons/{itemId}`|只使用原目标 ID|templateCode、safeLabel、actionAllowed。无可披露依据返回空理由，禁止重算旧事实|
|POST `/suggestions`|prefix、locale、limit，建议最多 10 条|suggestions[{text,kind}]、dictionaryVersion。禁止原词进入 URL 或持久历史|
|GET `/image-examples`|仅隔离试验可用，禁止请求携带图片链接|只返回本机合成的样板数组，每项为 label、mediaType、data。data 为样板 Base64，用户请求体不提供下载通道|
|PUT `/images/{c}`，DELETE `/images/{c}`|受限二进制和媒体类型，建议仅 JPEG/PNG、单张 5 MiB、解码 1600 万像素内|仅返回短期 imageRef、状态、expiresAt。GET 回查不返回原图。删除幂等且先撤引用，清理异步完成后可核查。未批上传不发请求|

**本人路径核对示例。** 试点客户端以操作号 A 请求一批 FEED，取回交付 D、测量版本 P、曝光 E 和资格 R。网络中断后用 A 查回 D。若后来启用 P2，旧资格仍依 P 和原到期时刻核验，已撤权的主体直接拒绝。以 V 提交 E、R、P 的可见回执，再以 C 提交点击。重发 C 或对 E 另号重报同一点击，都只能产生一条有效点击；用 P2 替换 P、跨主体引用 R 或过期后补报可见，均不得新增有效事实。

**演示交互样例。** 下例为 27/28 的同候选策略对照结果节选。应展示回退，不允许从相同实际策略推断优胜。

```json
{
  "batchId": "compare-17",
  "comparable": false,
  "blockers": ["SAME_EFFECTIVE_STRATEGY"],
  "sides": [
    {"requested": "v1", "served": "rule", "reason": "ok", "artifact": "rules-3"},
    {"requested": "onnx", "served": "rule", "reason": "not_ready", "artifact": "rules-3"}
  ]
}
```

<a id="money"></a>

## 6　目录、计费、回传与资金 · 17～18、42～45

**已有沙箱。** CNY 六位小数、每次计费 HALF_UP，上海预算日，跨日按预占日结清。首版图文 CPM 按单次曝光报价，创意至少 50% 连续可见 1 秒、页面隐藏重置；五分钟资格到期前由服务端接受。CPA 五分钟、自签发计时、转化可先到等待可见，一资格最多一次收费。各类型按原资格规则，不能把 CPM 阈值自动套给所有新产品。旧 chargedPrice 仅报价。正式来源、期初和政策等待 Q6。

**拟增正式交易。** 只接受获准的发布客户端，现有沙箱路由不变。建议 `PUT /api/delivery/v1/operations/{c}` 由引擎受理，输入 placement、scene、size、上下文引用，返回 operationId、最终 slots、服务端资格引用和 expiry。`PUT /api/delivery/v1/receipts/{c}` 接收 qualificationRef、kind、测量证据，给出 accepted、settlementRef 与当前状态，支持同路径 GET。两条路径新增到网关受保护清单；仅来源已批准且实际授权时可达。转化走独立服务器接口。引擎对相同 operationId 保留稳定请求摘要与每槽 prepare 标识，跨服务结果未知先查原 prepare，再决定续办或释放。签发不直接确认收入。

**管理接口。** 以下相对 `/api/advertiser/{advertiserId}`，按当前广告主和对象重验，操作员不能提交价格作为既有资格真值。

|接口|输入|输出与权限|
|---|---|---|
|GET `/campaigns`、`/campaigns/{id}`、`/campaigns/{id}/groups`、`/groups/{id}/ads`|状态、cursor、limit|父子与有效配置、自己的状态、继承限制、revision、allowedActions|
|PUT `/campaign-commands/{c}`|CREATE/EDIT/PAUSE/ACTIVATE/ARCHIVE/BIND，resourceRef、parentRef、expectedVersion、changes|受限目录回执和传播阶段。扩展可靠目录头校验，头与路径同号，绑定核对双方版本|
|PUT `/simulation-commands/{c}`，GET `/simulations/{id}`|计划版本、目标、出价、预算、窗口、受众引用|运行回执及区间、场景假设、覆盖、未支持项、有效期|
|GET `/conversion-events/{id}`、`/conversion-events`|受权事件引用或时间窗与 cursor|脱敏来源、接收/归因/结算三维状态、原因与时刻|
|GET `/finance/accounts/{id}`、`/finance/statements`、`/finance/entries`|币种、账户、账期、cursor|可用、冻结、已入账、在途、退款、期初期末、分录、差额与核对状态|
|PUT `/finance/commands/{c}`|TOP_UP/REFUND/REVIEW/REVERSE，accountId、amount、currency、originalRef?、expectedVersion、reasonCode、targetCommandId?|原号回执。经办、复核、只读分权，复核使用独立命令绑定原申请与摘要，拒绝自审与变更后批准|

**服务器回传。** `PUT /api/partners/v1/conversions/{eventId}` 与同号 GET 由受信来源调用，输入 orderRef、orderLineRef?、subjectRef、objective、occurredAt、value、currency、deliveryProof?、adjustsEventId?。source 与 advertiserId 由接入凭证解析。返回 eventId、acceptance、attribution、settlement 与 nextCheckAt?。金额为明确单位的十进制字符串。原始身份、支付凭据不能进入管理页面。实际渠道的身份、回调、查询、退款及日终文件协议冻结前不得连真实渠道。

**不变量与例子。** 预算 `0 ≤ held + charged ≤ limit`，锁定预算日和单一币种，资格 HELD 只允许转为已结算或已释放其一。重复、过期和跨日回执不能重扣。假设沙箱额度 10.000000，预占 2.000000 后可用 8.000000，次日按原日结清后 held 为 0、charged 为 2.000000、可用仍为 8.000000。重复回执不改变任何金额。资金凭证借贷按币种平衡，分录无物理删除。退款待办与成功合计不超过可退原额。账单按 `期初 + 已入账流入 − 已入账流出 = 期末` 复算，冻结只在余额结构内移动。科目映射、渠道手续费、税务及结算周期由 Q6 决定。

## 7　增量存储与恢复

下表是新增逻辑结构，具体 V 号取实施时各域下一个空号。表和列写中文注释，主键、非空、外键、版本、状态及金额约束由数据库执行。业务 SQL 只放相应数据源 Mapper XML。所有唯一性隐含受控范围，跨源只保存受权逻辑引用。

|所有者|核心表与唯一性|索引与恢复边界|
|---|---|---|
|离线/派生库|dataset_batch(id,digest,cutoff,state)，artifact_release(id,version,manifestDigest)，向量版本和作业运行账见 03、32|按输入摘要及版本防重复，按 state、nextAttemptAt、id 领取，租约版本防旧执行者提交|
|用户/行为/引擎各自主库|偏好头与规则见 34，session_event(sessionRef,seq)，交付快照及资格见第 4 节，各域独立回执和 Outbox|按主体、有效期查询；事件按原号重放。恢复时先应用撤销和删除，后放读|
|广告目录两片|campaign、ad_group、ad_group_binding，增加命令步骤与投影版本|按 advertiserId 路由。同片写和事件原子，跨片账按步骤恢复，禁止以目录提交宣称预算已生效|
|adDb|conversion_inbox 与订单效果见 44。finance_account(account,currency,version)，finance_request(commandId,state,channelRef)，journal(source,effectId,currency)，journal_line(journalId,lineNo,side,amount)，refund_hold(originalId,requestId)|渠道交易号及业务效果唯一，按原单和账户日检索。锁顺序固定，金额沿用核准的十进制精度，冲正追加。确认后才推进消费位点|
|管理域与执行方|model_version、feature_definition、feature_set、release_request、release_member、run_view，均按资源、版本和运行号关联|注册记录不可变，发布指针单写并校验旧版本。管理域持久受理与待发命令同事务，执行方同号去重，运行视图按事件版本更新|

**迁移顺序。** 读取现有迁移历史、表大小、锁预算和数据源绑定 → 先加表及兼容读 → 记录旧水位、分批回填、逐分区摘要核对 → 对照新旧读与增量追平 → 封旧写、核验唯一写入者与接流名单 → 小范围切读写 → 过兼容与保留窗口后再评估回收。大索引单独安排构建并核对有效性。历史脚本不改写，启动过程不自动批量迁移。回退保留已受理事实、映射、审计、原号查询和待办消费者；涉及新增不可逆事实时先走业务补偿与数据恢复，不能只换镜像。
