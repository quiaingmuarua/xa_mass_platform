# XA LLM 应用协作约定

本约定适用于 `xa-llm/`，继承[仓库根协作约定](../AGENTS.md)。XA LLM 作为 XA Mass 的独立消费应用，负责模型资源的供给、准入、调度需求与执行观测。应用 API 随 Boot 装配，工作台复用 Console，Worker Host 独立构建和交付。构建、运行和证据入口见[应用 README](README.md)。

## 应用可以决定什么

优先判断改动能否让调用者在给定资源和预算下完成更多有效工作。Playground 用于交互与诊断，双 Qwen3 提供可复现的参考负载。聊天产品体验、供应商协议适配和编码工具链按具体需求另行评估。

应用负责表达本轮需要的模型、声明 Worker 能力、把 Provider 的实际并行槽映射到副本，并组织对话历史、解释模型上游的 SSE、呈现执行者和终态。两个副本共享一个 Provider 时，判断容量要看该 Provider 的实际槽位。界面可以围绕这些问题演进。原生 Messages 是面向第三方客户端的推理入口，工具由客户端执行。

## 共享模型容量

Host 是部署单元。每个 Provider 用 `models` 声明能力集合，只按 `maxParallel` 展开副本。每个副本占一个执行槽，使用同一份模型集合。模型变化不更换注册坐标。在应用准入范围内，供给者可以独立变更组合并重启 Host。Handler 发起请求前再次核验原始模型，禁止替换或重放。

Worker 用 `chat.models` 上报 JSON 数组字符串。TARGET 负责通用集合求交。每轮按精确模型查询。整个推理 Channel 在同一 Pool 使用空条件补给，模型目录和用户权限变化不改变 Task 声明。总库存达标可能掩盖刚加入的稀缺模型，扩容前先核对实际派发。工作台按 Worker ID 去重展示总样本，按模型展示可重叠的声明，不能相加推算容量。共享上游额度由供给者分配。只有受信的资源才能接收私有输入，模型声明本身无法证明供应商身份。

## 平台与应用的分工

Server 和 Transport 支持流式执行。Server 负责已授权执行与路由的关联，Transport 沿已核验连接交付命令、增量、取消和终态证据。消息角色、历史、模型 ID 的含义和模型 Provider 的响应格式都由应用解释。Boot 同进程装配 Messages API 不改变这条边界。Matching 对通用属性和查询给出候选，Pacer 调度，Kernel 决定精确领取。

官方 Anthropic SDK、Claude Code 和 Playground 共用 Messages。模型目录和只读配置从同一份静态声明生成。保留上游和应用层的协议边界，不建设私有推理 DTO、CLI 或专属流事件。客户端关闭 HTTP 流只能确认停止接收，验收另查对应上游是否结束、同一 Worker 能否重新接单。

[工作台](README.md#console-workspace)的横向导航、模型归类、调度观测和只读配置归应用。Console 负责挂载、登录和页面授权。普通消费路径只读模型目录和本人的流，管理观测额外要求 `runtime.view`。复用平台已有的有界样本和状态接口，不在浏览器推算容量、资格或失败原因。配置和候选观测不能触发执行或创建 RPC Task。

供给端归 [worker-host](README.md#standalone-worker-host)。Host 用固定 Provider Key 加入部署指定的唯一供给组，受信 Basic 部署单独保留。一个组只使用一种远程准入方式。身份由 Runtime 按 scope、Group、Provider 用户和注册键确认。轮换同一用户的 Key 不更换身份，跨用户或跨认证方式不承接旧 ID。不改写 Redis 身份映射。

## Messages Gateway

每个已准入会话通过 [Server Result 探测](../server_jvm/README.md#managed-task-call) 观察一次执行。
写入通知只加速读取，回执仍由 HTTP Writer 核验。注销等待、消费者退出和 Worker 归还分别处理。
探测线程只交接有界结果，不运行应用解析、网络写入或取消回调。

官方 SDK 和 Claude Code 使用应用 Base URL 和 Consumer Key。保持 Messages 原生内容块、工具往返和事件顺序。每个请求独立调度，应用负责模型准入和 Provider HTTP 语义。复用 Chat 的私有输入与执行回执，禁止把请求正文写入 Redis 或把消费者认证转发到上游。只有收到终态证据才向客户端交付成功结束。资源供给端的上游密钥保留在 Host。真实订阅调用需单独授权并核对计费边界，Proof CI 只用受控上游。

## 独立交付与来源

通用 Host ZIP 在 Java 21 上独立启动。根示例只含凭据文件引用，`--config worker.json --check` 仅校验本地文件，不做网络请求或写状态。双 Qwen 参考安装归包内 `reference/`，两条路径必须消费同一份已核验的 JAR。

模型 ID 可以包含多个由斜线分隔的非空段。请求原名参与准入、匹配和执行，响应原名独立观测。不得根据名称差异推断模型等价。Host 的 `llm.hostKey`、`llm.providerId`、`llm.replica` 是自报来源。只用 Worker ID 去重，来源重名不能证明所有权。只读视角依赖既有 `runtime.view`，不采集上游地址、路径或凭据。

## 两端部署

独立 Host 通过同一个 `JavaWorkerManager` 的 `streamingReplica()` 为每个逻辑副本注册 Handler。按 Provider 分批 Prepare，每批最多 100 个停止的副本，注册键保持原值。四参数单副本入口继续使用 `JavaWorker.createStreaming()`。本地快照合并发布，区分连接、本地 HTTP Call 和 Runtime 成功回执。SDK 负责物理连接、保活、透明重连、取消投递、执行截止和回执。Host 负责启动副本、按明确冷却截止时间重新启动、等待模型就绪和发布本地快照。上游请求只能由 Handler 发起一次，取消动作绑定同一次 HTTP Call。HTTP 元数据与正文使用有序数据通道，调用诊断不得污染原生 Messages 响应。禁止在应用内另建 Worker WebSocket 或重放结果未知的请求。

[部署输入和两端操作](deployment/README.md)由应用维护，Distribution 将其原样装入标准 Runtime ZIP。平台机用 consumer 配置增量启用应用，Boot 装配同一 JVM，Console 共用原登录和授权。资源机独立安装 Host 并主动连接平台 Worker 入口。应用负责模型与资源语义，平台管理用户、授权和网关，资源机保管注册凭据、模型地址及上游密钥。任何一端都不远程管理另一端进程。

部署验收从标准 ZIP 启动，保留 Preview 的开发回归。核对两类制品时分开记录 Runtime 的 Server JAR 来源和 Preview 的候选 Host 来源。首次绑定、连接和属性可见是三个独立观测点。生产环境变更需要单独授权。

## 模型准入

在创建 Item 前核对 chat.use、chat Project 和已认证用户的模型权限。显式空名单拒绝全部用户。编码客户端标识只用于判断请求用途。配置视图不提供用户名单，Playground 只取 playgroundModels。常驻直连资源独立于 Magpie，真实验收按[公网开发任务](acceptance/README.md#public-development-session)另行授权和计数。

## 真实编码验收

[隔离编码任务](acceptance/README.md#released-coding-workload)使用正式 ZIP 和独立临时 Host。DeepSeek 工具结果须跨 Worker 交付，Claude Code 修改的文件由独立测试判定。受控用例先行，真实用例仅限经授权的批次。按提交前落盘的记录计数，未确认终态也占预算，换输出目录不能重置批次。直连验收与公网 Magpie 现场分开记录。

## 评估与小时报告

改动准入时区分 Runtime 实例的会话额度、候选库存和真实 Worker 并行度。JSON 和 SSE 共用预约，
HTTP 写入退出与 Worker 归还资源分别核验。[本地规模探索](acceptance/capacity/README.md#scale-exploration)
用同一批源码制品做单变量对照。单轮扫描负责筛选，稳定结论只取独立复测。保留未覆盖的 ID 数、
饱和、无效窗口和失败证据，不把隔离环境的线程、网关和调度配置带到生产或 Nightly。
规模实验的完整输出留在本地构建目录，仓库只提交复现条件、关键对照和结论边界的简短记录。

[固定负载挑战](acceptance/capacity/README.md#fixed-rate-challenge)用独立源码 Nightly 观察短流执行。
以窗口内核验成功的完整响应衡量吞吐，另查到达批次的成功率、消耗和排空时间。
比较前核对发生器校准、负载版本、机器条件和无效窗口。未达到目标时保留失败分布与原始目标。
轻量 HTTP 发生器限于隔离压测，业务验收继续用官方 SDK。性能成绩不参与合入门槛。

[流式容量实验](acceptance/capacity/README.md)在本地隔离环境手动运行。真实发布制品承担执行，受控上游模拟生成，校准和正式窗口分开。先核对资格、上游、内容和回执，再比较吞吐、延迟与资源成本。到达上游前的耗时包含多个阶段，不能直接归因给 Matching。按当轮吞吐选择的压力点可用于调查饱和，跨版本比较还需固定目标和可比较的条件。当前 Proof CI 只运行该实验的确定性检查。

[业务评估](acceptance/README.md#quality-and-cost)以独立判题的任务完成率和单位成功任务成本为主。缓存、延迟、实际副本和用量帮助解释结果。受控实验才允许暂停临时 Worker。公网 Hourly 只用 llmci 自然调度，遵守[已授权的模型和时段预算](acceptance/README.md#operating-hourly)，预算先登记再提交，不重放。仅发布脱敏证据。分别判断模型回答、判题限制和平台交付。副本可以共用上游账号，缓存命中率本身不能证明调度策略带来了收益。

## 从故障找到 Owner

- 选错模型，先对照 Messages 请求、模型查询和 Worker 实际声明。若通用资源查询表达不了需求，或资格判定与查询不符，带上具体用例交给 Matching Owner。
- Stop 已送达正确 Worker，上游仍在生成，查 Host 取消的是哪一次模型请求。取消送到错误连接，沿 Server 的执行绑定与 Transport 的投递查。
- 用户看到的流终态有疑问，先区分本地关闭、原始流终态和读取错误。客户端保留已收到的前缀，不重放结果未知的请求。验收要用固定版本的官方 Anthropic SDK，并独立核对服务端与 Provider 证据。
- 资源未接入时，依次核对 Host 认证模式、供给组配置、Prepare、WSS 身份核验、Matching 属性。用户 Key、注册 Key 和模型上游凭据不能互相替代，禁止失败后自动切到另一种认证模式。
- 核对实际派发时，用本轮回执的 Worker ID、Runtime 核验的模型属性及对应 Provider 的推理计数相互印证。进程启动或本地 socket 打开只能说明其中一步。
- 修改应用时先走对应的本地验收。独立构建使用选定的 SDK 制品，平台可以用候选 SDK 运行同一应用。公共契约确有缺口时，用失败用例说明需要哪个 Owner 提供什么能力。
