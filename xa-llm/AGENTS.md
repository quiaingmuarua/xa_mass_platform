# XA LLM 应用协作约定

适用于 `xa-llm/`，继承[仓库根约定](../AGENTS.md)。XA LLM 是独立的模型资源调度应用，通过 XA Mass 执行推理请求。先看[实现与证据入口](README.md#start-here)，按本次需求追到实际调用方。

## 独立 Owner Review

用给定的资源和预算，哪项改动最能帮助调用者完成更多有效工作？先找真实损失或明确的工程风险，再决定下一片。Playground 用于交互与诊断，双 Qwen 提供固定参考负载。聊天体验、供应商协议适配和编码工具链各按实际需求评估。

- 用调用路径说明**当前实现**，用带版本和负载的实测界定**已验证能力**。单列[工程目标](acceptance/capacity/README.md#engineering-target)，区分**已知限制**与解释现象的**待验证假设**。
- 对照[关键取舍](README.md#design-decisions)，区分配置问题、实现缺陷和公共能力缺口。先查应用能否用现有机制解决，再带具体反例找平台 Owner。
- 在相同条件下比较收益、代价和验证方法，指出什么证据会改变建议。维持现状、继续观察或做一次对照实验都可以是结论。按[工程证据原则](../AGENTS.md#engineering-evidence)决定是否值得长期回归。

## 平台与应用的分工

| 入口 | 归属与约束 |
|---|---|
| [Messages API](README.md#native-messages-gateway) | Boot 同进程装配。应用在创建 Item 前检查 `chat.use`、`chat` Project 和用户的模型权限。显式空名单拒绝全部用户。编码客户端标识只判断用途。 |
| [工作台](README.md#console-workspace) | Console 挂载、登录和页面授权。应用负责资源归类、观测、只读配置和 Playground。浏览器只提供 `playgroundModels`。管理观测另需 `runtime.view`，不暴露用户名单、上游地址、路径或凭据。观察不能创建 RPC Task 或触发执行。 |
| [调度](README.md#shared-model-capacity) | 应用把模型译成本次 Item 的精确查询。Matching 对通用属性集合求交，Pacer 组织补给和派发，Kernel 精确领取。共享库存达标仍可能缺少稀缺模型，扩容前核对实际派发。 |
| [执行与交付](README.md#data-path-and-execution) | Server 关联已授权执行与路由，Transport 交付命令、增量、取消和终态证据。应用与客户端解释角色、历史、工具和上游 SSE。客户端执行工具，每次请求独立调度。 |

保留 Messages 原生内容块、工具往返和事件顺序。HTTP 元数据与正文走有序数据通道，诊断不混入响应。只向已核验的执行交付私有输入，正文不写 Redis，消费者凭据不转发给上游。核验回执后才向客户端交付成功终态。不另建私有推理 DTO、CLI 或流事件。

## 供给与部署

- [Host](README.md#standalone-worker-host) 是部署单元。Provider 声明 `models`，按 `maxParallel` 展开副本。每个副本占一个执行槽，上报相同的 `chat.models` 数组字符串。供给者分配共享上游额度，变更模型集合时保留注册坐标。Handler 调用前核对原始模型，禁止替换。
- 每个副本用 `JavaWorker.createStreaming()` 注册 Handler。SDK 管连接、保活、透明重连、取消投递、截止和回执。Host 管副本、就绪、显式冷却和本地快照。Handler 只发起一次上游请求，取消同一次 HTTP Call。禁止自建 Worker WebSocket 或重放结果未知的请求。
- 每个部署只支持一个 Provider Group。同一组只用一种远程准入方式。Provider 用户在同一 scope、Group 下保留注册键，轮换 Key 后可取回原 ID。换用户或跨 Basic / Provider 模式使用独立身份，不改写 Redis 映射。模型上游密钥留在资源机。
- [部署配置](deployment/README.md)随标准 Runtime ZIP 交付。资源机主动连接 Worker 入口，两端独立运维。Host 示例只引用凭据文件，`--check` 只读本地。独立安装与双 Qwen 参考安装使用同一份已核验的 JAR。分开记录 Runtime Server 和候选 Preview Host 的制品来源，保留 Preview 开发回归。

## 从故障找到 Owner

- **模型不符**时核对准入、请求原名、Item 查询和 Worker 声明。单独记录上游返回的模型名，名称不能证明等价。通用查询无法表达需求或候选资格错误时找 Matching。
- **资源不可用**时分别查 Prepare、WSS 核验、属性可见性、实际绑定和上游调用。只用 Worker ID 去重，模型行可重叠。`llm.hostKey`、`llm.providerId`、`llm.replica` 是自报来源。结合回执与可用的 Provider 计数验证派发。
- **停止或终态异常**时保留已交付前缀和原始失败证据。客户端关闭只确认停读。取消送错连接查 Server / Transport，正确送达后上游仍生成查 Host。核对上游结束及同一 Worker 再接单。

## 选择证据

从[验证导航](README.md#verification)选择最小证据。开发与 Proof CI 使用受控上游和本地 Qwen。公网变更、真实计费和订阅验收按授权范围执行。[公网开发任务](acceptance/README.md#public-development-session)和[隔离编码任务](acceptance/README.md#released-coding-workload)先登记预算再提交。未知终态仍计数，换目录不重置。直连与 Magpie 证据分开，只发布脱敏结果。

[Hourly](acceptance/README.md#operating-hourly) 只用受限身份自然调度，控制副本资格的对照实验只暂停隔离环境的临时 Worker。区分模型答案、判题限制和平台交付，缓存读数不能证明亲和性收益。[容量实验](acceptance/capacity/README.md)在本地隔离环境手动运行，Proof CI 只检查它的确定性夹具和报告。
