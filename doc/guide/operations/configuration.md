# 配置放在哪里

Status: current configuration ownership guide.

日常管理先区分启动参数、在线业务配置和运行状态。部署者在启动前提供 PostgreSQL 和 Redis 的连接信息，
平台和各应用通过管理入口维护长期业务记录。数据归属见 [Server 决策表](../../../server_jvm/README.md#storage-and-runtime-data-ownership)。

## 配置归属表

| 要改变什么 | 维护入口 | 生效与保留 |
| --- | --- | --- |
| 端口、profile、工作目录、数据库和 Redis 坐标 | [本地启动器](../../../distribution/server/README.md#source-launch)及 [Boot](../../../server_boot_jvm/README.md#pages-and-configuration) | 启动时校验部署身份和 Redis scope。只有 Runtime 需要业务数据库连接，独立 Worker 和 SDK 无需数据库凭据。 |
| Project 的 Pool 与无 Pool 定向调度权限 | [Server Project 目录](../../../server_jvm/README.md#projects-and-explicit-rpc-tasks) | 首次启动将宿主 Project 声明导入 PostgreSQL 并记录初始化标记。删空后重启仍为空。管理员可在 `/runtime/projects` 创建和编辑可管理的 Project。撤销显式用户授权、等待任务回收使该 Project 的 Task 目录为空后，即可删除。模块声明由所属 Scenario 维护。 |
| 在已注册 Group 上启用具名 Pool 实例及其查询函数 | [Server Pool 实例目录](../../../server_jvm/README.md#projects-and-explicit-rpc-tasks) | 管理员可在 Worker 页的「Pool 观测与管理」创建 `ANY`、`WINDOW`、`TARGET` 或 `QUALITY` 实例。Server 保存定义并立即更新 Matching，重启后重新加载。调用方还须获得相应 Project 绑定。 |
| 启动装配的 Pool、独立查询、属性索引和反馈绑定 | [Boot 宿主配置](../../../server_boot_jvm/README.md#project-topology)及 [Matching Owner](../../../worker_matching_jvm/README.md#fixed-resource-composition) | 由宿主配置和模块声明装配。宿主的具名固定窗口可与反馈一起启用。动态 Pool 读取的窗口、冷却或质量属性仍需各自的数据来源。 |
| Group catalog 中的事件声明 | [Server Group 准备](../../../server_jvm/README.md#workergroup-and-worker-preparation) | catalog 是声明；不能替代已安装 Handler |
| Java Worker 的数量、事件、属性、inventory | [Simulator JSON](../../../worker_simulator_jvm/README.md#one-configuration-one-entry) | Host 启动装配；数量调整保留已有身份坐标 |
| Android Worker 能力与应用生命周期 | [Android Host](../../../xa-android/README.md) | 由独立应用及 SDK 装配 |
| Batch Checks 的检查项、参数、单价、执行绑定 | [保存与激活](../../../scenarios/batch-checks-jvm/README.md#模块内配置存储) | 保存更新 `batch_checks.configuration`。显式激活时校验宿主依赖并更新 Catalog，重启时读取已保存配置。旧 Task 保留创建时的快照。 |
| Messages 应用到 Group 的选择 | [Messages applications](../../../scenarios/message-campaigns-jvm/README.md#worker-供给与装配) | 新建 Task 解析；旧 Task 不随映射改写 |
| 用户、角色、Project 授权与访问密钥 | [Server 用户目录](../../../server_jvm/README.md#user-directory-and-access-keys) | PostgreSQL 保存账号、权限和密钥哈希。提交成功后发布内存快照，鉴权使用该快照。 |
| 模型、渠道、个人 Key、内置供给和消费明细 | [XA LLM](../../../xa-llm/README.md#historical-usage-and-standard-value) | 配置和历史在 `llm` 中。请求读取已确认的价格和权限快照，完成后异步批量写入用量。 |
| 代理商和客户归属 | [客户运营](../../../xa-llm/README.md#customer-operations) | 平台管理员在 XA LLM 创建代理商，开通成员时选择归属。账号和登录凭据哈希属于 `platform`，固定关系在 `llm.customer_agents`。分组决定消费权限和价格。 |
| 用户 USD 余额 | [Server 账户](../../../server_jvm/README.md#user-credit-accounts) | PostgreSQL 保存共享账户，模型消费和批量检查各自保存扣款依据。旧积分只作迁移核对 |
| 有限 Task 的归档与保留时间 | [Server retention](../../../server_jvm/README.md#finite-task-retention) | Boot 提供保留参数。历史发布到 `history`，Runtime 与历史独立到期。 |
| RPC Result 空闲过期 | [Boot RPC Result 配置](../../../server_boot_jvm/README.md#rpc-result-configuration) | 实际 RPC Result 写入刷新整个 HASH 的 TTL；不回收 Item 或 Task |
| RPC 终态 Item 回收 | [Boot 可选回收配置](../../../server_boot_jvm/README.md#rpc-terminal-item-retention-configuration) | 默认关闭；与父级 retention 一同启用后才维护，不因安装或升级而启用 |

consumer 默认启用 Batch Checks 和 Messages，但不自动提供应用、检查项、Group 或 Pool。
使用[两业务组合样例](../../../distribution/server/src/main/dist/examples/consumer-business/README.md)准备有效外部配置。
只用一个业务时关闭另一个；纯平台 consumer 显式将两项 `enabled` 设为 `false`。
缺配置时启动失败，不会自动套用 Preview 演示数据。

## 用户密钥与 Worker 凭据

首次部署按[数据库初始化步骤](../../../distribution/server/POSTGRESQL.md#provisioning)导入私有用户种子。
启用 Batch Checks 时一并提供检查配置。已有部署按[升级与恢复流程](../../../distribution/server/POSTGRESQL.md#upgrades-and-recovery)
操作。重启读取已提交的记录，修改种子文件不会改变线上账号。公开开发密钥仅限本地示例。

Console 和 XA LLM 可使用当前标签页的访问密钥或[已绑定的 GitHub、Google 浏览器登录](../../../server_jvm/README.md#browser-login)。自动化使用独立授权的平台访问密钥。通过 Server 管理用户、角色、Project 授权和密钥。
新密钥只显示一次，替换或清除后旧密钥不能用于新请求。已创建 Task 的归属保持不变。

外部供给 Worker 使用具备供给资格的用户身份接入。
[网关凭据](../../../distribution/server/src/main/dist/examples/staging-ingress/README.md)只用于通过入口。
[连接冷却](../../../server_jvm/README.md#worker-connection-cooldown)属于运行时准入，解除后仍需核对连接和调度状态。

平台登录密钥和个人消费 Key 只保存哈希。平台受管的内置上游凭据加密后入库，主密钥由部署者在库外独立保管。
Remote Host 的上游凭据留在供给方。

## 数据保留与文件位置

有限 Task 的 [Runtime 与 Storage](../usage/workbench.md#有限任务的-runtime-与-storage) 分开读取。
两种保留期都从首次终止计时，读取不会延期。历史 API 只显示已发布且未过期的记录。
[Boot 保留配置](../../../server_boot_jvm/README.md#finite-task-retention-configuration)控制清理时间，不影响用户余额与已提交扣款回执。

升级前按[备份与恢复指南](../../../distribution/server/POSTGRESQL.md#upgrades-and-recovery)记录部署身份、
Redis scope 和主密钥版本。数据库备份只覆盖 PostgreSQL，恢复时还须核对 Redis 和 Host 状态。
旧部署的业务数据走[离线导入](../../../distribution/server/POSTGRESQL.md#offline-import)。

RPC 的消费、Result idle TTL 和可选终态 Item 回收要分别配置和判断；见
[RPC 结果读取与回收](../usage/workbench.md#rpc-结果读取与回收)。其中只有终态 Item 回收需要显式启用，
它不提供 Storage 历史。不要用有限 Task 的历史保留期推算 RPC 可重读或去重的期限。

## 新增一个 Batch Checks 检查项

同一个结果协议可以复用现有静态契约；新协议需要先实现契约代码。一个可执行检查项
至少需要同时具备：

1. Worker Host 安装对应完整事件名的 Handler。
2. 注册 Group 并声明事件。Batch Checks 在启动和激活时均校验宿主绑定，所需的 Pool 和查询函数须在该 Group 的宿主配置中启用。使用分配窗口时，还需为该事件配置更新窗口属性的反馈。
3. Batch Checks 配置绑定检查类型、Group、event、refill、selector、参数与正整数单价。
4. Server 在启动或显式激活时通过宿主依赖校验，执行时有符合查询条件的在线 Worker。

在[配置页面](../usage/batch-checks.md#管理检查配置)保存并激活后，检查有效 Catalog，再用一小批已知答案核对实际执行。

## 配置已保存，为什么行为没变

先比较“已保存”和“当前生效”的指纹。不同表示有待激活的修改。激活返回 409 时重新读取保存指纹；提示宿主依赖不足时，核对生效的 Group、事件和 Pool/query。两种情况下都可以继续用原有效检查。种子文档只在显式初始化时导入。

再检查观察的是新 Task 还是旧 Task。旧 Task 保存了检查类型、执行绑定、参数、分组大小
和单价，后续导入与结果解释继续使用旧快照。不能通过编辑当前配置改变已创建任务。

调整窗口长度或进行破坏性资源切换时，按 Owner 的要求使用独立部署验证。新 scope 必须与对应数据库的绑定一致，保留原环境数据。

## 提交前记录什么

记录实际使用的 profile、CLI、配置路径、部署标识、Redis scope、工作目录和代码或制品版本。
日志中的启动坐标和配置指纹可帮助区分环境；不要在工单或共享日志粘贴密码、
完整 Worker payload 或业务结果。
