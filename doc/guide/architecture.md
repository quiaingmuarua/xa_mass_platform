# 架构与关键概念

Status: current human architecture projection.

XA Mass 同时跟踪 Task/Item 的工作进度和 Worker 的资源、属性与执行资格。
执行结果和外部观察会影响下一轮派单。[调度主线](../kernel/scheduling-overview.md)
描述两者如何衔接。

## 平台如何对外提供价值

Project 可以独立承载原始 Task。调用方可在已有授权 Project 中提交一批工作，或使用已准备的 RPC 通道持续调用。
Scenario 可围绕 Project 提供专用界面、输入校验、计费和结果解释。有独占输入 Owner 的 Project 通过其业务入口提交。

Provider 通过 Worker 提供已安装的 Handler；Consumer 通过 Task 提交工作。Provider 资格决定一个用户能否向部署指定的 Group 接入 Worker，Project 绑定决定调用方可使用哪些资源。提供 Worker 的用户与拥有 Task 的用户可以不同。Runtime 根据 Item 的选择条件匹配、派发并收敛结果。

```mermaid
flowchart TD
    C["调用方<br/>工作台 · HTTP 客户端（含 SDK）"] -->|"提交工作 · 读取进度与结果"| R
    S["可选 Scenario<br/>Batch Checks · 消息活动"] --> R
    L["XA LLM<br/>独立工作台 · Messages / Responses"] -->|"按模型提交 Item"| R
    subgraph CP["Control Plane · 低频管理"]
        A["用户授权 · Project 绑定 · Pool 实例"]
        G["Group 注册管理"]
    end
    A -.->|"授权快照"| R
    G -.->|"注册状态（Redis）"| R
    R["Runtime / Tasks · Server 准入<br/>授权 Project 内的有限 Task 或 RPC 通道<br/>Task 供给 · Item 查询"] --> E["Execution Runtime · 调度与投递<br/>Kernel · Pacer · Matching · Transport"]
    E -->|"Commands 经 Server 路由投递"| W["Worker Hosts<br/>Java / Android Worker 执行已安装的 Handler"]
    W -->|"可选增量 · 执行结果 · 属性报告 · 后续业务观察"| E
```

创建有限 Task 或准备 RPC 时，Server 从用户和 Project 目录快照检查授权，并从 Redis 核对目标 Group 已注册。
这两项检查通过后，仍需有具备相应 Handler 的 Worker 才能完成实际工作。[Project 与 Group 准入](../../server_jvm/README.md#projects-and-explicit-rpc-tasks) · [新执行需求的改动归属](../../README.md#choosing-where-a-new-requirement-belongs)

Pool 扩展明确分为两层，避免把控制面 API 演变成通用动态规则引擎：

- **机制级扩展（Pool Type，Java 代码 + TCK）**：新增一种候选选择机制（新的 Pool Type），必须在 [Matching](../../worker_matching_jvm/README.md#extending-worker-pooling-code-level-registration-contract) 中以受控 Java 代码实现并接入 `PoolRegistration` 与 `PoolStrategyContractTest`。
- **平台级扩展（Pool Instance，零代码闭环）**：基于已有 Pool Type（如 `ANY`、`WINDOW`、`TARGET`、`QUALITY`），通过 `/api/v1/pools` 注册具名 Pool 实例、绑定 Group，再授权给 Project 即可直接用于 Runtime Task / RPC，无需编写代码或重启。API 只负责实例化平台已具备的机制。

## 应用与平台如何协作

独立消费应用（Independent Consumer）自己定义业务目标、资源需求、交付方式和验收依据。
共用仓库、进程或登录体系不改变这项分工。[XA Android](../../xa-android/README.md)
从发布 SDK 构建设备端应用。[XA LLM](../../xa-llm/README.md) 的 API 由 Boot 同进程装配，
子站独立登录和导航，与 Console 共用构建、登录方式和主题。[成员开通](../../xa-llm/README.md#member-access)复用平台用户目录。资源提供者可独立部署 Java Worker Host。

XA LLM 目前提供 Anthropic Messages 接口。用户组限定可用渠道和型号，个人 Key 在组内为每个厂商选择至多一条渠道。Gateway 将请求名称解析为实际模型 ID，核对用途和授权后提交一个 Item。Matching 按实际模型和已核验的全局渠道筛选候选，Pacer 组织派发，Kernel 精确领取。启用[亲和](../../xa-llm/README.md#session-provider-affinity)时可以优先复用合格实例，客户端执行工具期间不占用 Worker。

Host 是部署环境，保管本机配置和上游凭据。一个 Provider 实例用 `(hostKey, providerId)` 标识，所有型号共享这份实例的并发。假设两个副本都支持 A 和 B，两种型号合计仍只有两个执行槽。

[Worker 的生命周期和任务交付](../../xa-llm/README.md#worker-ownership-and-lifecycle)有两条路径。以启用远程管理的 XA LLM 为例，管理和推理 Worker 由同一进程启动，使用同一供给账号。

| 操作 | 如何执行 |
| --- | --- |
| 调用模型 | XA Mass 选择合格的推理 Worker，Adapter 直接向它交付命令。 |
| 停用实例 | Server 通过 Task RPC 定向到 Manager Worker。它的 Handler 调用本机管理能力，停止接单、排空在途请求并关闭相应副本。 |

WorkerManager 对一组明确的 Worker 具备实际启停和恢复能力。能查询状态或发送普通业务指令，本身不足以说明具有这种控制权。管理操作仍遵守平台的调度和租约规则。

## 先认识运行对象

| 对象 | 作用 | 不应混同 |
| --- | --- | --- |
| Task / Item | 一份工作配置和其中的执行项；有进度、重试、终态与结果 | 多个业务种子可能属于一个 Item |
| Worker / Group | 执行端身份及其能力/资源归属 | Group catalog 不是实际 Handler 清单 |
| Event / Handler | 完整事件名和 Host 中处理它的本地代码 | Report 事件不是可调用能力 |
| Project | Server 的业务归属，以及指定 Worker Group 上可使用的 Pool 和无池 Targeted 调度范围 | 不拥有独立调度器、Pool 库存或 Worker 配额 |
| Properties | 接受的 Worker/Platform 事实，供规则解释 | 连接状态、执行资格与业务事实分别成立 |
| Pool / query | 有限候选库存及对 Item 输入的查询解释 | 候选不是已预约的执行权 |
| Score / lease | Kernel Owner 控制的调度坐标和执行 fence | 外部模块不得自行解码或计算坐标 |

## 工作如何执行

```mermaid
flowchart TD
    U["业务页面或 API"] --> S["Server 准入与 Task/Item"]
    S --> P["Pacer 选择本轮工作"]
    P --> M["Matching 查询候选"]
    M --> K["Kernel 当前执行准入与 Item claim"]
    K --> D["Pacer Command → Server / Adapter"]
    D --> W["Worker Handler"]
    W --> R["执行结果与后续观察"]
    R --> O["各 Owner 更新进度、结果与资源"]
    O --> P
```

Task 的供给声明驱动 Pool 补给，调度每个 Item 时再执行其具名查询。有限 Task
的 Item 可以使用 Project 在该 Group 授权的 Pool 或无池定向函数。原始 RPC
另有[通道准入约束](../../server_jvm/README.md#projects-and-explicit-rpc-tasks)。
通过 Pool 或按 Worker ID、号码取得候选后，都由 Kernel 检查当前 Worker 与 Item 并写入精确执行资格。

图中的箭头不是一次原子事务。成功执行、Result 保存、Item 终态和 Worker 释放可能
分别发生；其中某一步失败不意味着其他步骤自动回滚。
调度 fence 也不能停止已经准入的 Handler，或保证外部业务副作用 exactly-once。

### 流式执行与取消

一次已领取的执行可以只返回最终结果，也可以在执行期间交付增量。
[Java Streaming Handler](../../transport/worker-core/README.md#streaming-execution)
复用 TASK 的 Command 和终态 Report。平台处理执行与连接的关联、交付和结果收敛。
模型 ID、消息角色、工具内容和会话历史由应用与客户端解释。

在 XA LLM 中，Worker Handler 按选定的原生协议访问上游。Messages 支持 JSON 和 SSE，Responses 使用 SSE。
应用在核验回执后才交付成功终态。Playground 在浏览器内执行本页工具并发起下一次独立推理。
关闭 Playground 的流只能确认客户端停止接收。
服务端检测到断开后，请求原执行提前结束。当前流式 Worker 在 Handler 退出或确认不会进入后，
才尝试发送普通终态 Report。缺少有效终态证据时，仍由现有租约机制恢复。
核对资源归还需要独立观察上游结束及同一 Worker 后续接单。
见[交付合同](../../transport/worker-delivery-contract/README.md#streaming-task)与
[逐阶段证据](../../xa-llm/README.md#turn-evidence)。

## 谁可以决定和写入

| Owner | 责任 |
| --- | --- |
| Kernel | 机械调度状态、Task/Item/Worker 资源、Score、精确 claim 和 Redis 操作 |
| Pacer | Kernel 上的生产策略、轮次、供给、重试恢复及生命周期 |
| Matching | Properties、资格解释、Pool/index 与有界候选证据 |
| Server | API 准入、身份与 Project、路由关联、业务用例和资源装配 |
| Transport | 已决定 Command 的投递、连接及 Worker 本地执行 |
| Scenario / Host / Frontend | 业务解释、能力和设备状态、观察与用户交互 |

Server 和 Transport 不选择替代 Worker，不接管租约、Item claim 或任务最终收尾。
未来的授权架构迁移可以调整边界，但不能把权责变化藏在普通清理中。

## 身份与数据边界

平台用户通过 Access Key 登录，Server 按当前角色与 Project 授权决定可用操作。
采用 [Provider 接入](../../server_jvm/README.md#external-worker-providers)时，Server 在 Worker 注册时记录供给用户，连接时核对归属。同一供给用户在原 scope 和组内轮换密钥，保留原注册坐标即可复用 Worker 身份。供给用户与 Task 的提交者可以不同。

`hostKey` 用于关联部署和注册坐标，不授予接入或管理权限。内置 Worker 和历史受信接入可能没有关联的平台用户。归属、当前供给资格、连接状态和执行回执需要分别核对。
细节见 [API 认证](../../server_jvm/README.md#access-key-front-door)和
[Worker 准备](../../server_jvm/README.md#workergroup-and-worker-preparation)。

## 数据归属与恢复

判断数据放在哪里，先看谁维护它、哪些操作必须一起成功。跨重启保留的 Worker 登记身份仍由 Redis 管理，
持续写入的 XA LLM 消费明细则由 PostgreSQL 保存。详见[存储原则](../../README.md#storage-principles)和
[数据归属表](../../server_jvm/README.md#storage-and-runtime-data-ownership)。

| 数据 | 如何理解和读取 |
| --- | --- |
| 平台及应用业务记录 | PostgreSQL 17 保存账号、授权、可管理的 Project 和 Pool、补给策略、检查配置、模型、价格与消费明细。各业务 Owner 维护自己的 Schema、约束、事务和访问逻辑，平台统一迁移、备份和恢复。 |
| 运行状态 | Redis 保存 Worker 登记、调度状态、当前 Task、Item、Result 及批量检查的启动意图。每类状态由原有 Owner 按各自原子操作合同维护。 |
| 进程内状态 | 管理变更提交后发布内存快照，供认证和调度读取。Matching 按活跃需求维护候选库存。重启恢复补给策略后，候选按现有机制重新建立。 |
| 有限 Task 历史 | Server 把冻结后的任务归档到 PostgreSQL，核对发布成功后才允许释放对应的 Redis 数据。历史有效期内可通过 Storage API 读取，不能恢复执行。 |
| RPC 结果 | 消费读取会取走当前 Result。写入刷新 HASH 的空闲期限，可选维护另行清理终态 Item。RPC 不生成有限 Task 历史。 |
| 部署与外部资源 | 部署者独立保管连接配置、TLS 和加密主密钥。Remote Host 的配置和上游凭据由供给方保管。临时输入和导出按各自操作的生命周期清理。 |

启动装配的 Pool 和模块声明的 Project 在通用管理 API 中只读。Batch Checks 激活配置时可以更新本模块的 Project 绑定。
查看[配置归属](operations/configuration.md)与[Runtime/Storage 使用方式](usage/workbench.md#有限任务的-runtime-与-storage)，
精确保留和失败规则仍以 [Server 数据合同](../../server_jvm/README.md#finite-task-retention)为准。

## 三种观察要分别看

连接告诉你 Adapter 当前看到什么；Properties 告诉你已接受哪些事实；
调度状态告诉你当前是否能尝试取得执行资格。已连接 Worker 仍可能占用、恢复中，
或不符合某个业务查询。Pool 内候选也可能在最终执行准入时过期。

Convergence 包括执行结果、释放和超时等内部反馈，也包括连接、属性、Probe 等外部观察。
它是行为视角，不保证每条反馈可靠交付或所有状态最终自动修复。
业务使用投影可能有损，不能把窗口观察计数解释为严格预留配额。

管理员设置的 [Worker 连接冷却](../../server_jvm/README.md#worker-connection-cooldown)
控制物理连接准入，独立于调度 PAUSE 和 Pool 资格；解除冷却不会清除 PAUSE，
断开连接也不会取消已经准入的 Handler。

## Direct Call 与任务不同

Direct Call 由调用方指定目标，通过现有 Adapter/Worker 执行并等待一次关联回复。
它不创建 Item，不取得 Kernel 调度租约，不提供任务重试或持久结果查询。
调试成功只能说明这次调用取得回复，不能证明 Worker 可调度。

## 运行拓扑与规模

Boot 在一个 Java Server 进程中装配 API、Kernel/Pacer、Matching、Adapter 和启用的
Scenario。每个部署绑定一个 PostgreSQL Database 和一个 Redis scope，Worker Host 独立运行。
同一数据库只允许一个 Runtime 持有运行权，每个 Redis scope 只允许一个 Server 启用 Pacer。
源码 launcher 可以同时管理本次 Server、Java Host 与选定 Android App，
但进程启动不改变这些模块的权限。

当前模型是少量有界活跃 Task、每 Task 多个 Item、有限 Group 内大量 Worker。
大量活跃 Task/Group、多租户隔离、分片或分布式调度需要另外论证；
增加线程不会自然分散 Redis Owner 热 key。
可用的规模证据与口径见[实测能力](capabilities.md)，各证明的边界见[验证](verification.md)。
