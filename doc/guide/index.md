# XA Mass 使用与开发指南

Status: current user and developer guide entrypoint.

XA Mass 将一批工作交给 Java 或 Android Worker 执行，记录进度、结果与后续观察，
并根据 Worker 的状态和能力继续分配工作。Host 安装实际能力，平台负责通用任务与执行流程。
先选择你要完成的工作，再进入需要的机制。

## 从这里开始

| 你的任务 | 阅读路线 | 完成标志 |
| --- | --- | --- |
| **第一次了解项目** | [平台架构图](architecture.md#平台如何对外提供价值) | 能用一个例子说清 Project 管哪些资源、Worker 执行哪个动作、调用方如何取得结果 |
| **使用与运维现有环境** | [认识并接管环境](operations/deploy.md#release-preview) → [配置与生效](operations/configuration.md) → [按现象排障](operations/troubleshooting.md) | 知道环境身份、可用业务、状态含义和变更入口 |
| **在本地体验** | [快速启动](quick-start.md) → [第一个 MD5 任务](first-task.md) | 核对真实 Worker 的执行、费用、三个答案和 CSV |
| **让 Agent 修改代码** | [按任务定位](development/index.md)。接入新 Worker 动作时可参考[能力接入走读](development/walkthrough.md)。 | 找到这次改动的 Owner、实现、调用者和对应断言 |

已有环境不要求安装 Preview 的演示能力；以该环境生效的 Catalog、授权和实际 Host 为准。
项目理解和普通开发使用仓库证据；只有明确的部署、现场诊断或公网验收任务才访问主机。

## 可以使用哪些能力

新执行需求先在已有授权 Project 中选择有限 Task 或 RPC。需要改变资源范围、Worker 能力或业务流程时，见[需求归属判断](../../README.md#choosing-where-a-new-requirement-belongs)。

| 要完成的工作 | 入口 | 使用前确认 |
| --- | --- | --- |
| 一批原始 Item，核对数量后批准执行 | [有限 Task 工作台或 HTTP API](usage/workbench.md#选择执行方式) | Project 允许原始输入，绑定资源能满足 Item 的查询，Worker 已安装对应 Handler |
| 持续调用已准备的 RPC 通道 | [RPC 工作台或 HTTP API](usage/workbench.md#选择执行方式)，程序也可用 [Java SDK](../../examples/runtime-client/README.md#raw-rpc-on-an-existing-any-enabled-project) | 通道归属、可用资源及逐项 `messageId` |
| 对指定 Worker 或 Adapter 发一次诊断调用 | [Worker 观察页的 Direct Debug 或 Direct Call API](usage/workbench.md#选择执行方式) | 页面选择单个 Worker，API 可指定 Adapter 或其下的 Worker，结果随本次调用返回 |
| 查询有限 Task 的历史输入与结果 | [Storage 任务历史](usage/workbench.md#有限任务的-runtime-与-storage) | 管理员可查询当前 scope 已发布的归档，operator 从业务入口查看有权访问的历史 |
| 管理用户、密钥、USD 余额、Project 绑定与 Worker 接入 | [配置与数据归属](operations/configuration.md) | 用户的 Project 授权与 Project 可用的 Pool／定向查询分别配置 |
| 导入号码或文本、报价、批准扣费、导出分类 CSV | [Batch Checks](usage/batch-checks.md) 或 [Java SDK 示例](../../examples/runtime-client/README.md#batch-checks-on-local-preview) | 已启用 Scenario，检查配置、用户USD 余额、Group 资源和实际 Handler |
| 发送消息并查看送达、已读和回复 | [Messages](usage/messages.md) | 已启用 Scenario，应用已绑定 Group，接收端具备相应能力 |
| 接入模型推理或编码 | [标准 SDK](../../xa-llm/README.md#standard-sdk-without-session-headers)、[Claude Code](../../xa-llm/README.md#personal-development-session) 或 [Desktop](../../xa-llm/README.md#desktop-gateway-and-discovery) | 从 `/llm` 取得 Base URL 和模型 ID，使用本人的消费密钥。需有 `chat.use`、`chat` Project 和模型权限。普通调用无需 Session ID |
| 在受信机器上提供模型资源 | [独立 Worker Host](../../xa-llm/README.md#standalone-worker-host) | 核对 Worker 接入地址与身份、模型上游凭据、模型集合和实际并行额度 |
| 查看供给、调度与执行结果 | [工作台](../../xa-llm/README.md#console-workspace)、[执行证据](../../xa-llm/README.md#turn-evidence) | Providers 展示有界通道样本，管理观测另需 `runtime.view`。区分模型准入、平台回执、消费者终态和独立判题 |

`consumer` 默认启用 Batch Checks 和 Messages，需提供外部业务与资源配置；Worker 独立接入。
`preview` 提供三个场景和 Java Simulator，公开 Mock 只模拟页面。演示中的注册查询、短信、
收件端不代表真实外部服务；页面声明也不会安装 Worker Handler。

## 按任务逐步认识概念

使用业务先认识 **Task / Item、Worker / Group、Event / Handler、Result**。
运维再区分 **环境版本、两类凭据、配置生效、Runtime / Storage**；
开发资源选择时进入 **Properties、Pool、query**，修改调度才深入 **Score、lease、Pacer**。
[架构图](architecture.md)解释关系，[验证](verification.md)说明证据边界，
[能力记录](capabilities.md)给出有日期和条件的实测结论。

本指南解释当前构建的操作与导航。精确字段、状态和生命周期由同版本 Owner 维护，
入口见[仓库阅读路径](../../README.md#reading-path)和[文档职责索引](../README.md)。
项目持续迭代，不承诺旧 API、配置或数据形状继续兼容；随包文档也不代表最新 main。
