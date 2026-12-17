# 开发与 Agent 入口

Status: current task-oriented development navigation.

第一次了解项目，可先读[根 README 的有限任务示例](../../../README.md)和[架构图](../architecture.md#平台如何对外提供价值)。
已有具体任务时，从下表进入对应 Owner。修改前按 [AGENTS](../../../AGENTS.md) 核对 HEAD、工作区和用户要求，保留无关改动。

日常开发先沿实际调用方找到 Owner，再针对本次改动做本地验证。用户只要求本地验收时，交付工作区改动和验证结果；需要 PR 时，再检查受影响的 CI。
Android Worker、认证和公网连接能力也遵循这条路径；需要真实链路时，使用本地
Server／Adapter、设备及测试网关或现有 CI fixture。GCP 地址、凭据和主机状态不是
开发前提。项目理解和代码 review 默认不读取线上记录；只有任务明确包含部署、
现场诊断或公网验收时，才进入下面的环境维护路线。

## 选择阅读路线

| 开发任务 | 从哪里开始 | 继续读什么 |
| --- | --- | --- |
| 修改模型消费、供给或工作台 | [XA LLM 协作契约](../../../xa-llm/AGENTS.md)与[实现导航](../../../xa-llm/README.md#implementation) | 请求校验和终态看 Messages 入口与 Writer，上游请求看 Handler，资源资格和偏好看实际模型及 Provider，通用交付看[流式执行路径](../architecture.md#流式执行与取消) |
| 判断绿色 CI 是否掩盖退化 | [验证指南](../verification.md#如何审查看似正常的运行) | 核对原始样本、工作负载、判据和可比较的历史运行，再判断是测量偏差、合同变化还是实现问题 |
| 新执行需求或实验 | [需求归属判断](../../../README.md#choosing-where-a-new-requirement-belongs) | 选定业务归属合适的 Project，用一个具体 Item 说明要执行的动作、Worker 选择条件和预期结果，据此定位需要改动的部分。 |
| 完整技术交接 | [仓库摘要](../../../README.md) → [完整行为主线](../../kernel/scheduling-overview.md) | 状态 Owner、主调用链、失败边界、代码与 proof 入口明确后停止扩展 |
| GCP／Release Preview 维护 | [环境定位与交接](../operations/deploy.md#release-preview) → 只读核对环境记录 | 确认实际版本、配置坐标及已完成／待补验收；需要升级才读目标版本说明，需要修代码才进入对应 Owner |
| 局部修复 | 对应 Owner 的受影响章节与修改点 | 直接调用者、消费者、最近的断言和相应验证 |
| 新 Worker 能力 | [接入走读](walkthrough.md) → [Worker Core](../../../transport/worker-core/README.md#message-path)；Android 从[能力集合](../../../xa-android/capabilities/README.md)与 [Host 装配](../../../xa-android/worker-demo/README.md#runtime-behavior)进入 | 核对 Host 安装和 Group 事件声明，通过实际入口验证 Handler 结果。使用 Scenario 时再核对其输入转换与结果解释。 |
| 用已有 Handler 和 `checkType` 注册新 `checkId` | [新增检查能力](../usage/batch-checks.md#管理检查配置) | 核对宿主已有的 Group、事件、Pool 和查询，保存并激活配置，从有效 Catalog 创建新 Task 验收 |
| 新增或改变 Batch Checks 输入／结果协议 | [具名执行契约](../../../scenarios/batch-checks-jvm/README.md#具名执行契约) | 对照实际 Worker Handler 的载荷、Scenario 的结果解释和已有 Task 快照 |
| Java 业务程序或 CI 调用 Runtime | [Java SDK 公共操作](../../../runtime_client_jvm/README.md)和[独立示例](../../../examples/runtime-client/README.md) | RPC 调用复用 owner 已获授权的通道，Batch Checks 通过业务 SDK 导入、报价和批准。程序创建或追加原始有限 Task 使用 [Server HTTP API](../../../server_jvm/README.md#projects-tasks-and-results)。 |
| 修改 Pool/query/Properties | [Matching Owner](../../../worker_matching_jvm/README.md) | qualification/refill、消费、失败规则及实际调用者 |
| 修改调度、租约、重试或恢复 | [Kernel 索引](../../kernel/README.md)与 [Pacer](../../../kernel_pacer_jvm/README.md) | 受影响主线、机械 Owner、Policy、装配与 Redis proof |
| 修改 API、认证或用户权限 | [Server 响应合同](../../../server_jvm/README.md#api-reference-and-response-contract)与[认证/用户目录路径](#认证与用户目录) | DTO、请求 caller、目录发布、前端与 OpenAPI snapshot |
| 修改有限 Task 保留或历史查询 | [有限任务历史路径](#有限任务保留与-storage) | 冻结/发布/释放、独立 Storage 准入、场景解释及页面切换 |
| 修改 RPC 消费或回收 | [RPC 数据路径](#rpc-消费与回收) | 分开确认 take、Result idle TTL 和可选终态 Item 回收 |
| 修改 Worker 连接冷却 | [连接冷却路径](#worker-连接冷却) | Server 决策、Adapter 身份准入/撤路由、SDK run 生命周期 |
| 修改启动或交付 | [启动与交付路径](#启动与交付) | 实际 profile、业务依赖、源码/ZIP launcher 与归档消费断言 |
| 修改页面 | [Frontend Owner](../../../frontend/README.md) | route、source/API、Mock、访问与操作状态 |

“局部”修改如果改变其他 Owner 的输入、状态、调用次序或生命周期，应扩展到对应跨模块
链路。阅读结束的标准是影响已经闭合，而不是打开过多少文件。
GCP 环境维护使用上面的专项路线，不要求先通读完整调度主线。普通 PR 不附加
线上验收、部署或重启，也不以“尚未在 GCP 验证”作为未完成理由。

## 从问题追到实现与断言

下面是入口指针，不替代 Owner 或 [Proof Registry](../../testing/proof-registry.md)。
按当前问题选一条；确认受影响的写入者、直接消费者和失败断言后即可停止扩展。
调度问题另见[主线的代码与断言指针](../../kernel/scheduling-overview.md#production-and-proof-pointers)。
链接到测试表示断言存在，不表示本次改动已执行或通过该测试。

### 认证与用户目录

先读 [access-key front door](../../../server_jvm/README.md#access-key-front-door)和
[用户目录](../../../server_jvm/README.md#user-directory-and-access-keys)。请求从
[AccessKeyFilter](../../../server_jvm/src/main/java/com/xa/mass/server/api/AccessKeyFilter.java)
取得 caller；[UserDirectory](../../../server_jvm/src/main/java/com/xa/mass/server/user/UserDirectory.java)
负责目录与密钥发布。对照 [Filter 例外表断言](../../../server_jvm/src/test/java/com/xa/mass/server/api/AccessKeyFilterTest.java)
和[目录持久化、密钥替换、已准入 caller 与外部文件修改断言](../../../server_jvm/src/test/java/com/xa/mass/server/user/UserDirectoryTest.java)。
只改页面登录反馈时，闭合到 [Frontend 认证边界](../../../frontend/README.md#access-key-login-and-access)即可；
改变授权语义才继续追具体 Task/Scenario 操作。

### 有限任务保留与 Storage

先读 [finite retention](../../../server_jvm/README.md#finite-task-retention)和
[独立 history API](../../../server_jvm/README.md#finite-task-history-api)，沿
[TaskRetentionService](../../../server_jvm/src/main/java/com/xa/mass/server/task/retention/TaskRetentionService.java)
与 [TaskHistoryService](../../../server_jvm/src/main/java/com/xa/mass/server/task/history/TaskHistoryService.java)
定位维护和读取。现有[真实 Redis 保留断言](../../../server_jvm/src/test/java/com/xa/mass/server/task/retention/TaskRetentionServiceRedisIntegrationTest.java)
覆盖发布失败、释放及最终清理；[SQLite Store 断言](../../../server_jvm/src/test/java/com/xa/mass/server/task/history/TaskHistoryStoreTest.java)
覆盖分页前授权、scope 隔离、到期和完整导出。若改业务预览/CSV，继续到对应 Scenario Storage controller；
若只改入口或状态提示，到 [Frontend retention views](../../../frontend/README.md#finite-task-retention-views)及
[历史页面断言](../../../frontend/tests/task-history.test.ts)闭合。

### RPC 消费与回收

分别读 [消费和 idle TTL](../../../server_jvm/README.md#rpc-result-consumption-and-idle-reclamation)、
[可选终态 Item 保留](../../../server_jvm/README.md#rpc-terminal-item-retention)。消费等待从
[TaskRpcCallService](../../../server_jvm/src/main/java/com/xa/mass/server/task/call/TaskRpcCallService.java)进入，
维护从 [RpcTaskItemRetention](../../../server_jvm/src/main/java/com/xa/mass/server/task/retention/RpcTaskItemRetention.java)进入。
[消费 Redis 断言](../../../server_jvm/src/test/java/com/xa/mass/server/assembly/kernel/RpcResultConsumptionRedisIntegrationTest.java)
检查竞争 take、写刷新 TTL 及执行资源不变；[回收 Redis 断言](../../../server_jvm/src/test/java/com/xa/mass/server/task/retention/RpcTaskRetentionServiceRedisIntegrationTest.java)
检查默认关闭、两阶段清理及排除服务自有 RPC／有限任务。涉及响应丢失再追
[消费交接断言](../../../server_jvm/src/test/java/com/xa/mass/server/task/call/TaskRpcConsumptionHandoffTest.java)；
仅改说明时不扩展成有限历史迁移。

### Worker 连接冷却

先读 [Server 冷却决策](../../../server_jvm/README.md#worker-connection-cooldown)，从
[WorkerConnectionControlService](../../../server_jvm/src/main/java/com/xa/mass/server/worker/connection/WorkerConnectionControlService.java)
追持久化后撤路由。[Service 断言](../../../server_jvm/src/test/java/com/xa/mass/server/worker/connection/WorkerConnectionControlServiceTest.java)
区分决策保存、撤路由失败和原请求重试；
[Adapter 连接断言](../../../transport/netty-adapter/src/test/java/com/xa/mass/workerdelivery/adapter/netty/internal/connection/WorkerConnectionMechanismTest.java)
检查活动/待验证连接撤销及迟到 allow。只有触及已准入 Handler/Reporter 或重连时，
才继续读对应 [Worker run](../../../transport/worker-core/README.md#one-worker-run)与
[Android callback/close](../../../transport/android-worker/README.md#callback-admission-and-close)合同。
连接冷却不替代 PAUSE 或 Matching 资格。

### 启动与交付

先读 [Boot profile 装配](../../../server_boot_jvm/README.md#platform-and-preview)及
[Distribution source launch](../../../distribution/server/README.md#source-launch)。代表实现是
[ServerBootConfiguration](../../../server_boot_jvm/src/main/java/com/xa/mass/serverboot/ServerBootConfiguration.java)、
[本地运行装配](../../../distribution/server/local_runtime.py)及[统一 archive verifier](../../../distribution/archive_tools.py)。
[Consumer 业务断言](../../../server_boot_jvm/src/test/java/com/xa/mass/serverboot/ConsumerBusinessIntegrationTest.java)
检查默认业务的外部配置、执行与重启；[launcher 断言](../../../distribution/server/src/test/python/test_run_preview.py)
和[archive 断言](../../../distribution/server/src/test/python/test_verify_preview_archive.py)检查源码/ZIP 边界及自有资源清理。
验证解压后启动 Runtime 并接入 Simulator，选 [Runtime And Worker SDK Distribution](../../testing/proof-registry.md#runtime_distribution)。
验证外部 Java Caller 和 Worker 用候选 SDK 接入、在 Project 获得 Pool 授权后调用自定义 Handler，选 [Independent Runtime Consumer](../../testing/proof-registry.md#independent_consumer)。
验证多个业务在同一 Preview 中共存，选 [Product Coexistence](../../testing/proof-registry.md#product_coexistence)。

## 变更、验证与文档维护

变更范围、Owner 与调用者闭合、交付时的证据说明遵循 [AGENTS](../../../AGENTS.md)。
通过[验证入口](../verification.md)和 [TESTING 选路](../../../TESTING.md#selection-decision)
选择本次变化所需的检查。
文档角色、当前指导的更新与历史证据保留见[文档索引](../../README.md)及其
[发布与维护规则](../../README.md#publishing-and-maintenance)。
