# XA LLM 应用协作约定

本约定继承[仓库根协作约定](../AGENTS.md)。XA LLM 是 XA Mass 的独立消费应用，核心业务是模型资源调度。应用 API 由 Boot 同进程装配，独立工作台与 Console 同包构建，内置 Host 可选启用，远程 Worker Host 独立构建和交付。使用、实现与证据入口见[应用 README](README.md#start-here)。

## 设计和审查

- 从健康供给下的真实使用出发，先说明首次派发、连续调用、同会话并行和多用户共享怎样工作，再处理这些流程中的异常。用给定资源和预算下完成的有效工作评价改动。
- **引入业务概念、资源层级、调度实体或持久状态前，必须主动提醒用户**，说明现有抽象的缺口、替代实现和长期维护成本。未达成共识的设想不进入生产合同。
- 即使功能、测试和性能目标全部通过，仍须独立检查资源、复杂度和重复实现。对照普通 Java Worker、Simulator 和已有批量路径，区分 Host、Provider、副本及单次调用的固定成本、空闲开销和增长趋势。报告异常、证据和未知项。
- 复用现有环境、已核验制品和对应 Owner 的 Proof。按问题选择最小有效验证，临时诊断不自动进入 CI。只保留必要的关键证据、失败复现条件和授权台账，清理本次产生的临时副本，不清理其他任务的现场。

## 协议与资源边界

**Anthropic Messages 是当前唯一支持的推理业务协议。** 直接实现原生合同，不建设多协议框架、中间推理 DTO、协议转换层或专用客户端协议。Host、Provider、Worker、资源管理、Session 亲和和调度各有独立业务语义。审查时追问每个字段由谁解释、用于作出什么决定。

| 边界 | 负责的决定与证据 |
| --- | --- |
| XA LLM 入口与 HTTP Writer | 解释客户端标识、请求字段和别名，校验输入并保留原生内容块、工具关联与事件顺序。区分 JSON 和 SSE，取得平台核验结果后独立判断业务终态并交付。 |
| XA LLM 资源与选路 | 检查用户和模型准入，用解析后的实际模型表达硬条件，用可选 Provider 偏好表达局部性。资源身份、容量与候选选择不依赖消息角色、工具、缓存字段或 SSE 事件。 |
| Host 与 Handler | Host 管理部署、Provider 配置和副本。Handler 按实际模型复核能力，发起一次上游 HTTP Call，处理认证、响应及该 Call 的取消。上游协议细节留在此边界。 |
| XA Mass | Server 关联已授权执行与路由，Matching 处理通用属性和有界候选，Pacer 组织补给与派发，Kernel 精确领取。Transport 交付命令、增量、取消和终态证据，无需解释模型协议。 |

[一次请求的执行路径](README.md#data-path-and-execution)区分平台回执、原生响应和消费者交付。XA LLM 负责模型资源选择、推理协议、业务输入、业务响应及消费者交付。[Server 流式调用](../server_jvm/README.md#local-streaming-rpc)负责执行提交、连接关联、私有输入移交、增量完整性、回执核验和取消控制。应用只在当前消费线程处理增量，不自行装配 Adapter 路由或注册第二份 Result 等待。平台核验通过且业务响应合法后才可写出成功终态。注销等待、消费者退出和 Worker 归还分别核对。

## 资源与准入

- 模型目录和资源供给可以独立变化。Gateway 决定哪些模型上架、对谁开放、用途和入口名称。内置与远程 Host 独立声明能力与容量，按实例校验模型子集和渠道映射。允许目录无供给、供给未上架。注册不授予访问权，下架不要求删除资源。
- 目录与供给用稳定的实际模型 ID 关联。当前每项目录服务直接使用该 ID 表达授权、调度目标、会话偏好和用量归属。客户端别名在入口解析，渠道上游名称由选中实例后的 Handler 精确映射一次。两端只替换顶层模型 Token，保留原生响应与其他请求原文。
- Provider 实例独立持有模型子集、凭据及容量。API Provider 是每份 Host 配置中复用的渠道约定。Model Provider 是目录声明的厂商归属。使用类型仅用于说明。相同实际模型下的实例须能接受相同用途和数据，不兼容时分开实际 ID。
- 静态关系在启动时校验并装配为不可变配置。新增字段时优先复用已有目录、实例和共享 Handler，按真实变化原因判断是否需要增加运行调用层级、存储或管理入口。Claude Code 为主动兼容基准，普通模型继续支持无 Session 的标准 Messages。

- 直接复用平台公开的输入合同和服务，包括 `WorkerQuery`、`RefillTarget` 和 `TargetPoolAdmissionService`。应用声明模型及亲和所需的属性，查询和补给的规范化交给平台。只在职责越界、实现泄露或实际复用困难时调整依赖，避免为减少依赖数量新增重复 DTO、透传服务或双边校验。

- [Host → Provider → Worker](README.md#shared-model-capacity) 是唯一供给层级。Provider 身份为 `(hostKey, providerId)`，跨 Host 同名、同账号或同 Key 均不合并。每份 `maxParallel` 由其全部模型共享，跨 Provider 的上游额度由供给者分配。配置、声明、已连接、可调度和实际在途分别取证。
- 创建 Item 前检查 `chat.use`、`chat` Project 和本人模型权限。显式空名单拒绝全部用户。编码客户端标识仅用于判断用途。别名精确解析一次，只替换顶层模型名，保留上游响应原名。别名不授予权限或新增容量，部署方须说明实际目标和计费模型。
- 保留单推理 Channel，每请求独立提交一个 Item。Worker 的 `chat.models` 为 JSON 数组字符串，TARGET 做集合求交。空条件补给共用一个库存目标，目录和用户权限变化不改变 Task 声明。库存达标仍可能遗漏稀缺模型，扩容前核对实际派发。
- 普通 Messages 请求无需 Session ID。按合格就绪候选数加权选择，禁止为无标识请求合成会话。[亲和](README.md#session-provider-affinity)只在受信组内启用，同模型供给须具备一致的用途、数据权限和计费条件。首次有效交付建立偏好，临时借用不改写，工具执行期间不占 Worker。历史和工具归客户端，缓存归上游。分别核对偏好、缓存读写和实际费用。
- [输入预算](README.md#messages-input-admission)按原始字节预约。独立检查解析、转义与交付的内存放大。仅向已核验的受信路由交付私有输入。正文不进 Redis，不把消费者认证转发给上游，模型密钥留在 Host。禁用模型替换和结果未知时的重放。

## 工作台与两端部署

[内置 Host](README.md#built-in-host) 与独立 Host 共享 Provider 校验、能力字段和模型执行代码。内置 Provider 共用线程安全的 Handler 和 HTTP Client，每份容量保持独立 Worker 身份。Adapter 运行中配置固定。只有停止接收新 Command 且活跃执行清空后，才允许替换配置并重新启动。注册身份可以长期保留，实际供给以当前装配、调度资格和执行证据分别核对。不要通过自动暂停、恢复、删除身份或另设并发限制来同步配置。

[独立子站](README.md#console-workspace)拥有登录、路由、导航、Playground 生命周期和成员开通流程，与 Console 共用构建、主题及当前标签页的访问密钥。成员登录只读取本人身份和授权模型。跨应用离开前提示清空对话、草稿及停止接收。Playground 仅使用 `playgroundModels`。全局[用量](README.md#usage)要求平台管理员，资源观测与 Provider 身份另需 `runtime.view`。按 Worker ID 去重并注明采样范围，不从样本推算空闲容量或上游健康。浏览、复制和观测不创建推理 Task。

[Server 用户目录](../server_jvm/README.md#llm-roles)唯一持有账号、凭据哈希与角色授权。应用提供受保护的角色预置，按实际能力与 Project 判断入口。持有 `chat.members.create` 的开通人仅可开通普通成员。禁止扩大模型权限、借用平台管理员身份、读取全局目录或补发既有凭据。交付页只在本次创建成功后持有明文，不写入日志、用量或存储。

鉴权、授权、业务准入独立决策，缺失或异常时拒绝。统计和诊断只被动观察，在应用边界隔离故障。关闭、替换、容量耗尽或观察器异常均不得改变派发、独占、取消、归还、回执和交付。协议边界只提取已有事实，统计口径、存储和页面独立演进。禁止在执行路径中聚合计数、按帧发事件或建设通用插件框架。

[部署输入](deployment/README.md)由应用维护，Distribution 原样装入 Runtime ZIP。平台机管理用户、授权与网关，资源机保管注册和上游凭据并主动连接。每组只用一种接入方式。固定供给用户与受信 Basic 身份分开，轮换同一用户密钥不更换 Worker 身份。跨用户或认证模式不承接旧 ID，不改写 Redis 身份映射或在失败后切换认证方式。

[独立 Host](README.md#standalone-worker-host) 使用 Java 21 和同一份已核验 JAR。根示例只引用凭据文件，`--check` 仅作离线检查。双 Qwen 参考安装在包内 `reference/`。复用一个 JavaWorkerManager、分批 Prepare 和合并状态快照。SDK 管连接、保活、重连、取消投递、截止时间及回执，Host 管启动、冷却后重启及就绪等待。保留独立单副本入口，不另建 WebSocket 或重连循环。

## 验证和故障定位

| 要回答的问题 | 最短验证路径 |
| --- | --- |
| 调度或权限是否正确 | 查实际模型、硬查询、Worker 声明和上游调用，用 [SDK 对照](acceptance/README.md#session-routing-and-pi)验证无标识调用、复用及借用。通用查询表达或执行有缺口时，带具体反例交给对应 Owner。 |
| 执行是否闭合 | 关联 Worker ID、Runtime 绑定与回执、上游计数及[消费终态](README.md#turn-evidence)。Stop 只说明停止接收，另查绑定路由、Handler 取消、上游结束和后续接单。排查接入依次核对认证、Group、Prepare、WSS 和属性。 |
| 哪种客户端需要实测 | 标准协议用固定 SDK，编码任务按[客户端与证据](acceptance/README.md#client-evidence)选 CLI 或实际 Harness。Desktop 验证其特有行为。区分验收方使用 Pi 客户端和让 Claude Code 修改 Pi 源码。 |
| 交付、效率和业务价值 | 发布用标准 ZIP 与独立 Host，保留 Preview 开发回归，分开核对 Server 和 Host 的制品来源。[性能工作负载](acceptance/capacity/README.md)看执行效率，保留失败、无效和冷启动结果。[业务评估](acceptance/README.md#quality-and-cost)按独立判题、用量和单位成功成本解释。 |

Proof CI 只用受控或本地上游。公网 Hourly 仅用 `llmci` 自然调度，遵守[模型和时段预算](acceptance/README.md#operating-hourly)。真实调用、部署和资源干预须有对应授权。直接供给与 Magpie 分开验收，跨 Worker 工具交付与代码测试分别判定。外部调用提交前登记，未知结果占预算，换目录不能重置。仅在授权的隔离对照中暂停临时 Worker。发布脱敏证据。
