# XA LLM 应用协作约定

本约定继承[仓库根协作约定](../AGENTS.md)。XA LLM 是 XA Mass 的独立消费应用，核心业务是模型资源调度。应用 API 由 Boot 同进程装配，独立工作台与 Console 同包构建，内置 Host 可选启用，远程 Worker Host 独立构建和交付。使用、实现与证据入口见[应用 README](README.md#start-here)。

## 接手 XA LLM

平台账号用于登录和管理。用户组限定可用渠道和型号，成员在这个范围内为个人 Key 选择渠道。远程 Worker 使用供给用户的 Access Key 接入获准的 WorkerGroup，推理渠道单独核准。
Host 描述部署环境，`hostKey` 用于关联本机配置和注册坐标。远程供给归属取自认证后的 Worker 注册记录，Host 无需另行注册或授权。
[WorkerManager 管理副本生命周期](README.md#worker-ownership-and-lifecycle)。开启远程管理后，同一进程用同一供给账号启动 Manager Worker，接收定向管理任务。推理任务直接交付给被选中的推理 Worker。
Release Preview 只走[一套升级与验收步骤](../distribution/server/README.md#external-host-handoff)。
旧版发布记录只说明当时的行为。功能关闭、入口隐藏、没有普通成员实际调用回执时保持待验收。
环境操作仍须用户明确授权。

## 设计和审查

- 从健康供给下的真实使用出发，先说明首次派发、连续调用、同会话并行和多用户共享怎样工作，再处理这些流程中的异常。用给定资源和预算下完成的有效工作评价改动。
- **引入业务概念、资源层级、调度实体或持久状态前，必须主动提醒用户**，说明现有抽象的缺口、替代实现和长期维护成本。未达成共识的设想不进入生产合同。
- 即使功能、测试和性能目标全部通过，仍须独立检查资源、复杂度和重复实现。对照普通 Java Worker、Simulator 和已有批量路径，区分 Host、Provider、副本及单次调用的固定成本、空闲开销和增长趋势。报告异常、证据和未知项。
- 复用现有环境、已核验制品和对应 Owner 的 Proof。按问题选择最小有效验证，临时诊断不自动进入 CI。只保留必要的关键证据、失败复现条件和授权台账，清理本次产生的临时副本，不清理其他任务的现场。

## 协议与资源边界

- [推理任务轮换](deployment/README.md#inference-task-rotation)保持单个逻辑 Channel 和一个接入位置。每轮使用新的物理 Task ID，另一位置完成退役后才能继续轮换。应用持有请求使用登记至最终交付结束，Server 核对服务身份和接入切换，Kernel 原子核对 PARK、无 ACTIVE 并封住输入和初始化。时间到期只触发尝试。沿用整 Task 回收，不在消费路径逐条删历史，不自动重放请求。

**Anthropic Messages 是当前唯一支持的推理业务协议。** 直接实现原生合同，不建设多协议框架、中间推理 DTO、协议转换层或专用客户端协议。Host、Provider、Worker、资源管理、Session 亲和和调度各有独立业务语义。审查时追问每个字段由谁解释、用于作出什么决定。

| 边界 | 负责的决定与证据 |
| --- | --- |
| XA LLM 入口与 HTTP Writer | 解释客户端标识、请求字段和别名，校验输入并保留原生内容块、工具关联与事件顺序。区分 JSON 和 SSE，取得平台核验结果后独立判断业务终态并交付。 |
| XA LLM 资源与选路 | 检查用户和模型准入，用解析后的实际模型表达硬条件，用可选 Provider 偏好表达局部性。资源身份、容量与候选选择不依赖消息角色、工具、缓存字段或 SSE 事件。 |
| Host 与 Handler | Host 管理部署、Provider 配置和副本。Handler 按实际模型复核能力，发起一次上游 HTTP Call，处理认证、响应及该 Call 的取消。上游协议细节留在此边界。 |
| XA Mass | Server 关联已授权执行与路由，Matching 处理通用属性和有界候选，Pacer 组织补给与派发，Kernel 精确领取。Transport 交付命令、增量、取消和终态证据，无需解释模型协议。 |

[一次请求的执行路径](README.md#data-path-and-execution)区分平台回执、原生响应和消费者交付。XA LLM 负责模型资源选择、推理协议、业务输入、业务响应及消费者交付。[Server 流式调用](../server_jvm/README.md#local-streaming-rpc)负责执行提交、连接关联、私有输入移交、增量完整性、回执核验和取消控制。应用只在当前消费线程处理增量，不自行装配 Adapter 路由或注册第二份 Result 等待。平台核验通过且业务响应合法后才可写出成功终态。原生消息完整结束后的单个独立 `data: [DONE]` 仅作传输尾标处理，不能替代 `message_stop`、停止原因或执行回执。注销等待、消费者退出和 Worker 归还分别核对。

## 资源与准入

- [严格渠道核验](deployment/README.md#qualified-channels)下，一份推理实例只属于一个全局 API Provider。直连与经中转接入分别登记。Host 保管地址及凭据。渠道映射只追加。已有实例保留目标、采用版本、使用类型和模型子集，日常编辑只调并发。换 Key 和启停单独维护，语义变化须创建新实例。受管内置退役须排空并保留 ID。
- 平台凭据用于登录与管理。模型发现和调用只允许个人 Key，Playground 使用登录身份及本人 Key ID 和预期渠道。每次执行取分组渠道与可信供给交集。发现、名称前缀、离线摘要及自报属性均不能授予资格。远程审批绑定认证身份、接入指纹与完整引用，撤权后重批须重新发布完整属性。管理 Worker 在推理实例停用后仍可处理管理任务。
- [实际模型 ID](README.md#actual-model-identity)用于目录授权、硬匹配、会话偏好和用量归属。厂商显式登记，渠道出口名由映射维护。用途、数据权限或消费限制不同的供给保持独立实际 ID，前缀、别名和使用类型均不能代替授权。改名须显式核对供需双方，保持用户范围、目标、凭据、注册坐标和容量。

- 模型库是正式型号、厂商、用途、别名与可选默认型号的唯一来源。登记后在线生效。Host 独立维护容量、采用版本和实际供给，授权不随容量变化。
- 目录与供给用稳定的实际模型 ID 关联。当前每项目录服务直接使用该 ID 表达授权、调度目标、会话偏好和用量归属。客户端别名在入口解析，渠道上游名称由选中实例后的 Handler 精确映射一次。两端只替换顶层模型 Token，保留原生响应与其他请求原文。
- Provider 实例独立持有模型子集、凭据及容量。Model Provider、Actual Model 和 API Provider 可在[全局定义](deployment/README.md#global-definitions)中先于 Host 独立登记。用户组决定渠道授权，实际模型 ID 关联供需。Host 可以用多个局部名称引用同一渠道。固定目标与认证创建后保持不变。独立 Host 在文件中指定本地地址，受管 Host 由部署者设定[访问范围](deployment/README.md#managed-upstream-access)，管理员在首次采用时确认本机目标。使用类型仅用于说明。相同实际模型下的实例须能接受相同用途和数据，不兼容时分开实际 ID。
- 模型库和授权变更在保存时校验并发布内存快照。已安装的渠道引用和实例保持原配置。新增字段时优先复用已有目录、实例和共享 Handler，按真实变化原因判断是否需要增加运行调用层级、存储或管理入口。Claude Code 为主动兼容基准，普通模型继续支持无 Session 的标准 Messages。

- 直接复用平台公开的输入合同和服务，包括 `WorkerQuery`、`RefillTarget` 和 `TargetPoolAdmissionService`。应用声明模型及亲和所需的属性，查询和补给的规范化交给平台。只在职责越界、实现泄露或实际复用困难时调整依赖，避免为减少依赖数量新增重复 DTO、透传服务或双边校验。

- [实例和共享容量](README.md#shared-model-capacity)按 `(hostKey, providerId)` 核对。跨部署的同名实例分别计数。实例所有模型共享 `maxParallel`，同一份订阅分配给多实例时由供给方核对总额度。配置、连接、调度资格和实际执行分别取证。
- 创建 Item 前检查 `chat.use`、`chat` Project、个人 Key、当前用户组对目标型号和所选渠道的授权。未入组或组停用时不能消费。编码客户端标识仅用于判断用途。别名精确解析一次，只替换顶层模型名，保留上游响应原名。别名不授予权限或新增容量，部署方须说明实际目标和计费模型。
- 每次推理向共享逻辑 Channel 提交一个 Item，物理 Task 按[轮换合同](deployment/README.md#inference-task-rotation)管理。Worker 的 `chat.models` 为 JSON 数组字符串，TARGET 做集合求交。空条件补给共用一个库存目标，目录和用户权限变化不改变 Task 声明。库存达标仍可能遗漏稀缺模型，扩容前核对实际派发。
- 普通 Messages 请求无需 Session ID。按合格就绪候选数加权选择，禁止为无标识请求合成会话。[亲和](README.md#session-provider-affinity)只在受信组内启用，同模型供给须具备一致的用途、数据权限和计费条件。首次有效交付建立偏好，临时借用不改写，工具执行期间不占 Worker。历史和工具归客户端，缓存归上游。分别核对偏好、缓存读写和实际费用。
- [输入预算](README.md#messages-input-admission)按原始字节预约。独立检查解析、转义与交付的内存放大。仅向已核验的受信路由交付私有输入。正文不进 Redis，不把消费者认证转发给上游，模型密钥留在 Host。禁用模型替换和结果未知时的重放。

- 正式执行统一使用[个人 API Key](README.md#personal-api-keys)。仅有目录的开发预览不能用于部署验收。Server 管理平台账号启停、外部绑定、角色与登录凭据。账号资格使用 `enabled`，不能用 `hasAccessKey` 代替，XA LLM 管理个人消费 Key 的哈希、用户组、成员归属及个人 Key 渠道选择，Host 持有上游凭据。每位用户最多属于一个组，组内可授予整渠道或固定型号子集。每把 Key 每个厂商至多一个渠道。默认值仅供预选，撤权后必须由本人重新选择。旧数据须离线核对迁移，仅保留能逐把证明消费范围和唯一渠道等价的旧 Key。平台业务数据由 PostgreSQL 持有，远端凭据由供给方保管。
- 实际模型与获准全局渠道同时约束领取。Session 只偏好合格实例。远程审批以核验过的供给账号、Host 和局部渠道为范围。发送私有输入前复核当前组是否仍允许原型号和原渠道，禁止在途改道或重放。原始调用记录保留当时去向。Worker 自报、旧库存或导入摘要均不能单独授权。

- [Desktop 兼容入口](README.md#desktop-gateway-and-discovery)按厂商限定客户端名称，仅个人消费模式开放。发现与推理复用模型资格检查。按实际模型核对用途、渠道资格、亲和和执行，禁止跨厂商映射、Native 别名回退及未经验证的能力声明。改指须确认新旧目标和新建会话风险。
- 本人撤销单把个人 Key 时，原子移除受保护的凭据记录和认证索引。提交和交付均需复核。不得把撤销解释为中断已经授权的发送或抹去历史 Usage。恢复旧备份须核对撤销记录。
- [消费倍率](README.md#personal-api-keys)归属用户组与全局 API 渠道，统一使用 USD。最终准入时固定分组、倍率和模型标准价。纯调价保持 Key 授权，Worker 与上游不接收消费价格。历史详情和汇总只读[当次记录](README.md#historical-usage-and-standard-value)，旧调用不按当前用户组补算。

- [实例调度冷却](README.md#instance-scheduling-cooldown)按当前可信 Worker 集合设置平台属性。连接、实例启用、人工 Pause、执行租约保持独立。截止时间只限制 TARGET 可用资格，禁止用断连或停用模拟冷却，禁止从页面样本推断全量副本。

- [实例额度保护](deployment/README.md#quota-driven-supply)由 XA LLM 低频读取显式绑定的额度事实。内置 Host 仅在部署者授权且实例显式开启时使用本机凭据读取固定官方地址。受管内置 Host 还可从获准的 Magpie 同源网关读取已有额度。远程 Host 继续使用快照。仅观察模式不写入。来源解释渠道信息，策略计算目标容量，沿用实例冷却控制执行。只续期已确认的自动期限，尊重人工操作。禁止把额度查询、写入和原始账号数据带入推理路径。并发容量只能提供软保护。

## 工作台与两端部署

扩展渠道时，先核对整渠道授权会影响哪些用户组和已签发的 Key。固定型号子集保持原范围。要让新型号获得供给，使用新版本的本地引用和新实例。旧引用的映射仍逐项匹配时，旧实例可以继续服务。修改已有出口须另建渠道。

模型库、消费授权和受管供给分别存储。定义失效时保留已安装的本机配置，停止无法核验的私有输入交付。不得用旧映射、Worker 自报或离线摘要补足资格。恢复存储后重新核对授权、渠道和实际执行。

工作台按用户任务组织。个人模型目录只表达消费资格。资源总览、模型供给、API 渠道、实例及 Host 用同一批观测表达供给关系，按实际模型 ID 关联目录。配置声明、Worker 样本、网络、调度和单次调用证据分别注明来源。页面与运行时层级按使用需求决定。

正式资源视图只读取当前身份可见的真实数据。缺失映射和并发预算保持未知。开发预览复用正式展示组件，模拟管理仅限本地演示管理员，修改和调用记录只保留在当前文档内存中。切换身份必须隔离会话及个人用量。

Host 配置声明说明部署者提供哪些资源，Worker 与调度观察说明平台看到了什么，调用回执说明某次执行发生了什么。三类证据按原有身份关联。渠道支持的模型只有被实例选中才有声明容量，多个模型共享同一个实例预算。

[文件配置工具](deployment/README.md#supply-configuration)只在当前管理员页面内生成部署输入和核对脱敏声明。该模式的凭据留在目标主机，部署者负责文件交付、校验、停机生效及恢复。独立 Host 仍由部署者管理。

[受管供给](deployment/README.md#managed-supply)限一个显式开启的 Runtime 内置 Host，与启动文件互斥。管理操作要求 `chat.use`、`chat` Project 准入及该项目的 `projects.manage`。只在专用管理视图显示固定目标。密钥只写，加密保存，禁止进入观察结果、日志、Worker 属性和浏览器持久化。一次指定实例的验证需要主动确认，可能计费，独立于正常推理和调度。工作台演示继续只用模拟凭据。

[Magpie 额度](deployment/README.md#magpie-subscription-observations)与模型发现独立。只读已有读数，同轮同源同凭据共享读取，按实例的实际映射核对唯一账号。保护依据必须有原采样时间并覆盖全部模型。账号、凭据或模型范围变化后重新确认，禁止持久化账号目录、代理供应商刷新或把账号选择带入推理。用[隔离实验](acceptance/README.md#magpie-subscription-lab)区分模拟上游、真实网关、实例目标、冷却与真实占用。

[Magpie 接入](deployment/README.md#magpie-gateway)向导辅助受管 Host 发现明确的上游渠道和模型。渠道前缀与模型厂商分别确认，完整上游名称沿用既有映射。一次输入的 Gateway Key 只发往管理员确认的目标，在实例中各自加密保存。发现不注册、不启用、不授权，不把 Magpie 自动路由或账号选择引入 XA Mass 调度。

网络范围由部署方设定，管理请求不能扩大。受管 Host 保持公网和本机渠道的目标边界，连接时核对全部解析结果。收紧策略保留启用意图，单个目标受限不破坏其他实例恢复。模型发现、推理与额度读取各自核对权限和去向。

SSE 原生终态、执行回执和消费者写出分别取证。忽略纯注释，拒绝终态后的异常业务事件。不得因可见正文、停止原因或连接关闭就推断成功。失败保留已观察用量，不自动重放，不建立成功亲和。

[内置 Host](README.md#built-in-host) 与独立 Host 共享 Provider 校验、能力字段和模型执行代码。内置 Provider 共用线程安全的 Handler 和 HTTP Client，每份容量保持独立 Worker 身份。每次安装的执行配置固定。受管实例必须先停接并排空到终态发送退出，才允许替换配置。空闲修改复用同一路径，繁忙时保持原服务。注册身份可以长期保留，实际供给以当前装配、调度资格和执行证据分别核对。不要通过自动暂停、恢复、删除身份或另设并发限制来同步配置。

[独立子站](README.md#console-workspace)拥有登录、路由、导航、Playground 生命周期和成员开通流程，与 Console 共用构建、主题和登录方式。浏览器 Session 与当前标签页的访问密钥独立，切换身份时废弃旧请求结果。成员登录只读取本人身份和授权模型。跨应用离开前提示清空对话、草稿及停止接收。Playground 仅使用 `playgroundModels`。全局[用量](README.md#usage)要求 chat 项目管理权限，该项目管理员可核对调用的 Host 和 Provider Instance。跨项目资源、原始 Worker 和内部 Task 身份另需 `runtime.view`。按 Worker ID 去重并注明采样范围，不从样本推算空闲容量或上游健康。浏览、复制和观测不创建推理 Task。

[Server 用户目录](../server_jvm/README.md#capability-roles)持有账号、凭据哈希、单一角色及资源范围。业务准入核对有效权限、Project 和资源归属。平台账号统一在 Console 管理。`chat.members.create` 保留可信委托开通，不能补发他人凭据或读取客户账单。

[邀请开户](README.md#invited-customers)复用成员首次加入、稳定方案和浏览器身份。代理商本人出资，双钱包划拨、客户归属、分组与成功回执同事务提交。编辑和轮换保留累计。验证最后一份预算竞争、重放、解绑及真实首次消费，禁止为了重试自动签发凭据或重发推理。

[客户归属](README.md#customer-operations)由应用持有。`chat` 的代理开户需要 `customers.create`，查账需要 `chat.customers.view`。申请编号与原端领取凭据分离，客户确认时重新验证代理权限及组身份版本。账号、可选分组和归属同事务提交。报表和导出从获准客户名单出发，覆盖未分组和零消费客户。分组变更只影响后续消费，撤权保留历史。

鉴权、授权、业务准入独立决策，缺失或异常时拒绝。统计和诊断只被动观察，在应用边界隔离故障。关闭、替换、容量耗尽或观察器异常均不得改变派发、独占、取消、归还、回执和交付。协议边界只提取已有事实，统计口径、存储和页面独立演进。禁止在执行路径中聚合计数、按帧发事件或建设通用插件框架。

[部署输入](deployment/README.md)由应用维护，Distribution 原样装入 Runtime ZIP。平台机管理用户、授权与网关，资源机保管注册和上游凭据并主动连接。远程推理和管理 Worker 均通过 Provider 接入。同一供给用户轮换密钥可保留注册身份。旧 Basic 配置只用于离线迁移核对，切换后重新核对 Worker ID，不改写 Redis 注册记录。

[独立 Host](README.md#standalone-worker-host) 使用 Java 21 和同一份已核验 JAR。根示例只引用凭据文件，`--check` 仅作离线检查。双 Qwen 参考安装在包内 `reference/`。默认整机复用一个 JavaWorkerManager，显式启用[远程管理](deployment/README.md#remote-instance-management)后按启用实例共享 SDK 资源、分批 Prepare，整机合并状态快照。管理 Worker 独立于推理副本，按供给身份和 Worker ID 定向。冲突或结果未知时重新读取主机配置，新修订不得沿用旧编辑内容。SDK 管连接、保活、重连、取消投递、截止时间及回执，Host 管启动、冷却后重启及就绪等待。保留独立单副本入口，不另建 WebSocket 或重连循环。

USD 账户由 Server 持有。收费组在模型提交前读取内存余额，完成时固定唯一消费事实，先扣可用额再释放并发。同一 Writer 只对本批新增调用在同一事务更新 PG 余额，不能依靠报表累计扣款。核对[收费规则](README.md#usd-credits)。

[个人 Key](README.md#personal-api-keys) 的稳定 ID、认证代际和配置修订分开核对。统一在执行准入处检查启停、期限和并发，金额限制只约束新的付费调用。结算只累计实际扣款，和 Usage、钱包增量使用同一批新增事实和同一事务。重置密钥保留配置、在途和累计。撤销不影响已发生的结算。

[计量保护](README.md#usd-credits)仅作用于实际模型、全局渠道和输出方式对应的新付费请求。完整交付且无法计量时保留具体原因、用量和零扣款。按单调时钟核对窗口与固定截止时间，已在途结果不改变暂停期限。实例证据仅供诊断，禁止据此改写 Worker 资格或重放请求。

[长期用量](README.md#historical-usage-and-standard-value)由应用独立持有。标准价格和消费倍率在准入时固定，完成时只投递一份有界调用事实。明细按调用身份异步追加，基础累计按用户和报告日增量计算。累计和进度共同提交，允许延迟和重建。明细、账号管理及推理独立于统计。成功与部分消耗分列。不得记录输入、输出、工具内容、会话或凭据，不以统计反推历史身份或影响本次推理。恢复、备份及异常窗口见[部署合同](deployment/README.md#usage-storage)。

## 验证和故障定位

工作台按实际操作组织接入。复用已有定义、Host 引用和授权接口，预设只辅助填表。分步写入应明确影响范围、已完成事项和恢复入口。凭据只在目标确认后提交，授权和启用分别确认。配置、执行路由、个人消费资格与单次调用证据分别展示。

[标准模型目录](README.md#standard-model-reference)仅在工作台按需读取随包发布的资料。服务预设保留受审目标和认证方式，型号来自目录和实际配置。新渠道由用户选择型号，不在前端维护推荐名单。参考更新不得改变真实出口、凭据、已采用映射、正式模型或用户资格。本人入组须核对影响，个人 Key 另行签发。

| 要回答的问题 | 最短验证路径 |
| --- | --- |
| 首次部署能否完成首单并持续运营 | [Operator Journey](acceptance/README.md#operator-journey) 从空业务目录出发，浏览器完成首单后再交给管理客户端。按供应商、运营者、消费者独立核对。界面卡点保留失败，禁止改用脚本预置业务资源或代替页面写入。 |
| 调度或权限是否正确 | 查实际模型、硬查询、Worker 声明和上游调用，用 [SDK 对照](acceptance/README.md#session-routing-and-pi)验证无标识调用、复用及借用。通用查询表达或执行有缺口时，带具体反例交给对应 Owner。 |
| 执行是否闭合 | 关联 Worker ID、Runtime 绑定与回执、上游计数及[消费终态](README.md#turn-evidence)。Stop 只说明停止接收，另查绑定路由、Handler 取消、上游结束和后续接单。排查接入依次核对认证、Group、Prepare、WSS 和属性。 |
| 哪种客户端需要实测 | 标准协议用固定 SDK，编码任务按[客户端与证据](acceptance/README.md#client-evidence)选 CLI 或实际 Harness。Desktop 验证其特有行为。区分验收方使用 Pi 客户端和让 Claude Code 修改 Pi 源码。 |
| 工作台边界与前后端契约 | 业务域统一通过 `shared/api.ts`（`useWorkspaceApi` / `apiTransportKey`）消费 `/api/v1/llm/*`，Preview 仅在传输层与外壳装配，禁止在业务域新增 `if (demo)` 双轨；用 [architecture.test.ts](web/tests/architecture.test.ts) 守住领域依赖、无环、类型化 DI 与 `preview/` 隔离，用 [openapi-contract.test.ts](web/tests/openapi-contract.test.ts) 对齐 [openapi.json](../frontend/public/reference/openapi.json) 与前端路径、Zod Schema 及 Preview Transport。 |
| 交付、效率和业务价值 | 发布用标准 ZIP 与独立 Host，保留 Preview 开发回归，分开核对 Server 和 Host 的制品来源。[性能工作负载](acceptance/capacity/README.md)看执行效率，保留失败、无效和冷启动结果。[业务评估](acceptance/README.md#quality-and-cost)按独立判题、用量和单位成功成本解释。 |

[Provider Simulator](provider-simulator/README.md) 是独立的开发上游，负责模拟账号、扣减、虚拟窗口与执行记录。快照导出在验收端完成，保留真实观测时刻。用[双 Host 实验](acceptance/README.md#provider-simulator)分别核对上游执行、平台回执与消费者交付。模拟时间不得进入生产时钟、冷却或调度逻辑。

Proof CI 只用受控或本地上游。公网 Hourly 仅用 `llmci` 自然调度，遵守[模型和时段预算](acceptance/README.md#operating-hourly)。真实调用、部署和资源干预须有对应授权。直接供给与 Magpie 分开验收，跨 Worker 工具交付与代码测试分别判定。外部调用提交前登记，未知结果占预算，换目录不能重置。仅在授权的隔离对照中暂停临时 Worker。发布脱敏证据。
