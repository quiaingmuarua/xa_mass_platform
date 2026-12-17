# XA LLM 应用协作约定

本约定适用于 `xa-llm/`，继承[仓库根协作约定](../AGENTS.md)。XA LLM 作为 XA Mass 的独立消费应用，对外提供 Anthropic Messages Gateway，负责模型资源的供给、准入、调度需求与执行观测。应用 API 随 Boot 装配，独立工作台与 Console 同包构建，Worker Host 独立构建和交付。构建、运行和证据入口见[应用 README](README.md)。

## 应用可以决定什么

应用的核心价值是模型资源调度。先检查健康资源下的首次派发、连续对话、会话内并行和多用户共享，再处理这些流程的异常分支。Performance Proof 观察实现效率，Evaluation 判断调度对质量、成本与体验的实际收益。

引入新的业务概念、资源层级、调度实体或持久状态前，必须主动向用户指出架构变化，说明现有抽象为何不足、可替代实现及长期维护成本。未经讨论的未来设想不得直接固化为生产机制。

优先判断改动能否让调用者在给定资源和预算下完成更多有效工作。Playground 用于交互与诊断，双 Qwen3 提供可复现的参考负载。对照普通 Java Worker、Simulator 及已有批量路径，说明新增资源属于 Host、Provider、副本还是单次执行。

## 共享模型容量

Host 是部署单元。每个 Provider 用 `models` 声明能力集合，只按 `maxParallel` 展开副本。每个副本占一个执行槽，使用同一份模型集合。模型变化不更换注册坐标。在应用准入范围内，供给者可以独立变更组合并重启 Host。Handler 发起请求前再次核验原始模型，禁止替换或重放。

Worker 用 `chat.models` 上报 JSON 数组字符串。TARGET 负责通用集合求交。每轮按精确模型查询。整个推理 Channel 在同一 Pool 使用空条件补给，模型目录和用户权限变化不改变 Task 声明。总库存达标可能掩盖刚加入的稀缺模型，扩容前先核对实际派发。工作台按 Worker ID 去重展示总样本，按模型展示可重叠的声明，不能相加推算容量。共享上游额度由供给者分配。只有受信的资源才能接收私有输入，模型声明本身无法证明供应商身份。

Provider 身份是 `(hostKey, providerId)`。跨 Host 同名、同账号或同 Key 均不合并。保留单推理 Channel，每次模型请求独立提交 TaskItem，执行结束即释放 Worker。

标准 Messages 是基础消费合同。模型匹配、容量分配、执行交付和缓存字段透传均不依赖 Session ID。默认按合格就绪库存加权选择，缺失、过期或丢失的会话关联不降低调度能力。稳定的客户端标识仅为[可选 Provider 亲和](README.md#session-provider-affinity)提供提示。编码专用模型仍单独校验客户端用途。禁止为无标识请求合成会话。

消费者管理完整历史与工具。上游决定 Prompt Cache 是否命中。分别核对偏好复用、缓存读写和实际费用。大输入按[原始字节](README.md#messages-input-admission)预约，独立检查解析、转义和交付的临时分配。

## 平台与应用的分工

Server 和 Transport 支持流式执行。Server 负责已授权执行与路由的关联，Transport 沿已核验连接交付命令、增量、取消和终态证据。消息角色、历史、模型 ID 的含义和模型 Provider 的响应格式都由应用解释。Boot 同进程装配 Messages API 不改变这条边界。Matching 对通用属性和查询给出候选，Pacer 调度，Kernel 决定精确领取。

[工作台](README.md#console-workspace)的布局、侧栏、模型接入与供给观测归应用。Console 负责挂载、应用切换、登录、主题和页面授权。普通消费路径只读模型目录和本人的流，管理观测额外要求 `runtime.view`。按页面读取有界样本，不在浏览器推算容量、资格或失败原因。导航、接入示例、配置和候选观测不能触发执行或创建 RPC Task。

供给端归 [worker-host](README.md#standalone-worker-host)。Host 用固定 Provider Key 加入部署指定的唯一供给组，受信 Basic 部署单独保留。一个组只使用一种远程准入方式。身份由 Runtime 按 scope、Group、Provider 用户和注册键确认。轮换同一用户的 Key 不更换身份，跨用户或跨认证方式不承接旧 ID。不改写 Redis 身份映射。

## Messages Gateway

官方 Anthropic SDK、Claude Code 和 Playground 共用原生 Messages。消费者显式携带历史并执行工具，不建设私有推理 DTO、CLI 或专属流事件。每次请求独立调度，保留原生内容块、工具关联和事件顺序。禁止把请求正文写入 Redis、将消费者认证转发上游或把上游密钥带出 Host。

每个已准入会话通过 [Server Result 探测](../server_jvm/README.md#managed-task-call) 观察一次执行。
写入通知只加速读取，回执仍由 HTTP Writer 核验。注销等待、消费者退出和 Worker 归还分别处理。
探测线程只交接有界结果，不运行应用解析、网络写入或取消回调。

HTTP Writer 核验终态后才能交付成功。客户端关闭只确认停止接收，另查上游结束和同一 Worker 复用。

## 独立交付与来源

通用 Host ZIP 在 Java 21 上独立启动。根示例只含凭据文件引用，`--config worker.json --check` 仅校验本地文件，不做网络请求或写状态。双 Qwen 参考安装归包内 `reference/`，两条路径必须消费同一份已核验的 JAR。

模型 ID 可以包含多个由斜线分隔的非空段。可选 `aliases` 只在应用入口精确解析一次。发现、准入、Provider 亲和、精确查询和 Host 核验共用同一份实际模型声明。只允许改写顶层模型字符串，保留其他输入以及上游响应原名。请求名称不能独立授予权限、提供执行容量或证明模型等价。部署方须公开说明实际调用与计费模型，不能根据客户端显示名推断供应商。

Host 的 `llm.hostKey`、`llm.providerId`、`llm.replica` 是自报来源。只用 Worker ID 去重，来源重名不能证明所有权。只读视角依赖既有 `runtime.view`，不采集上游地址、路径或凭据。

## 两端部署

独立 Host 通过同一个 `JavaWorkerManager` 的 `streamingReplica()` 为每个逻辑副本注册 Handler。按 Provider 分批 Prepare，每批最多 100 个停止的副本，注册键保持原值。四参数单副本入口继续使用 `JavaWorker.createStreaming()`。本地快照合并发布，区分连接、本地 HTTP Call 和 Runtime 成功回执。SDK 负责物理连接、保活、透明重连、取消投递、执行截止和回执。Host 负责启动副本、按明确冷却截止时间重新启动、等待模型就绪和发布本地快照。上游请求只能由 Handler 发起一次，取消动作绑定同一次 HTTP Call。HTTP 元数据与正文使用有序数据通道，调用诊断不得污染原生 Messages 响应。禁止在应用内另建 Worker WebSocket 或重放结果未知的请求。

[部署输入和两端操作](deployment/README.md)由应用维护，Distribution 将其原样装入标准 Runtime ZIP。平台机用 consumer 配置增量启用应用，Boot 装配同一 JVM，Console 共用原登录和授权。资源机独立安装 Host 并主动连接平台 Worker 入口。应用负责模型与资源语义，平台管理用户、授权和网关，资源机保管注册凭据、模型地址及上游密钥。任何一端都不远程管理另一端进程。

部署验收从标准 ZIP 启动，保留 Preview 的开发回归。核对两类制品时分开记录 Runtime 的 Server JAR 来源和 Preview 的候选 Host 来源。首次绑定、连接和属性可见是三个独立观测点。生产环境变更需要单独授权。

## 模型准入

在创建 Item 前核对 chat.use、chat Project 和已认证用户的模型权限。显式空名单拒绝全部用户。编码客户端标识只用于判断请求用途。配置视图不提供用户名单，Playground 只取 playgroundModels。常驻直连资源独立于 Magpie，真实验收按[公网开发任务](acceptance/README.md#public-development-session)另行授权和计数。

## 真实编码验收

[隔离编码任务](acceptance/README.md#released-coding-workload)使用正式 ZIP 和独立临时 Host。DeepSeek 工具结果须跨 Worker 交付，Claude Code 修改的文件由独立测试判定。受控用例先行，真实用例仅限经授权的批次。按提交前落盘的记录计数，未确认终态也占预算，换输出目录不能重置批次。直连验收与公网 Magpie 现场分开记录。

## 评估与小时报告

- [容量与规模](acceptance/capacity/README.md)在本地隔离环境运行。区分 JSON 与 SSE 共享的预约、候选库存、实际在途和终态归还。先看空闲与负载下的整组资源增长，再看有效吞吐和单位成本。上游前的等待需按阶段归因。原始输出留在本地，只提交复现条件、关键对照及结论边界。
- [固定负载 Nightly](acceptance/capacity/README.md#fixed-rate-challenge)比较同条件源码运行。保留失败、无效窗口、未覆盖身份和冷启动结果。隔离实验的临时参数不能带入生产或 Nightly。轻量 HTTP 发生器仅用于隔离压测，业务验收使用官方 SDK。
- [业务评估](acceptance/README.md#quality-and-cost)按独立判题的完成率和单位成功成本判断。分开模型结果、判题限制和平台交付。共享上游账号时缓存命中不能证明调度收益。仅隔离对照可暂停临时 Worker。
- Proof CI 只使用受控或本地上游。公网 Hourly 只用 `llmci` 自然调度，遵守[模型和时段预算](acceptance/README.md#operating-hourly)。提交前登记，不重放，只发布脱敏证据。其他订阅调用单独授权并核对计费边界。

## 从故障找到 Owner

- 选错模型，先对照 Messages 请求、模型查询和 Worker 实际声明。若通用资源查询表达不了需求，或资格判定与查询不符，带上具体用例交给 Matching Owner。
- Stop 已送达正确 Worker，上游仍在生成，查 Host 取消的是哪一次模型请求。取消送到错误连接，沿 Server 的执行绑定与 Transport 的投递查。
- 用户看到的流终态有疑问，先区分本地关闭、原始流终态和读取错误。客户端保留已收到的前缀，不重放结果未知的请求。验收要用固定版本的官方 Anthropic SDK，并独立核对服务端与 Provider 证据。
- 资源未接入时，依次核对 Host 认证模式、供给组配置、Prepare、WSS 身份核验、Matching 属性。用户 Key、注册 Key 和模型上游凭据不能互相替代，禁止失败后自动切到另一种认证模式。
- 核对实际派发时，用本轮回执的 Worker ID、Runtime 核验的模型属性及对应 Provider 的推理计数相互印证。进程启动或本地 socket 打开只能说明其中一步。
- 修改应用时先走对应的本地验收。独立构建使用选定的 SDK 制品，平台可以用候选 SDK 运行同一应用。公共契约确有缺口时，用失败用例说明需要哪个 Owner 提供什么能力。
