# 配置放在哪里

Status: current configuration ownership guide.

配置同一业务时可能涉及多份文件，因为它们控制不同的事实。先确定要改变的是
进程坐标、资源、Worker 能力，还是业务解释；不要把这些都塞进一个场景 JSON。

## 配置归属表

| 要改变什么 | 维护入口 | 生效与保留 |
| --- | --- | --- |
| HTTP/Adapter 端口、Redis、profile、进程工作目录 | [本地启动器](../../../distribution/server/README.md#source-launch)及 [Boot](../../../server_boot_jvm/README.md#pages-and-configuration) | 启动时解析；所有子进程使用同一份最终坐标 |
| Project 的 Pool 与无 Pool 定向调度权限 | [Server Project 目录](../../../server_jvm/README.md#projects-and-explicit-rpc-tasks) | 启用控制面 SQLite 后，首次导入宿主声明并记录初始化标记。删空后重启仍为空。管理员可在 `/runtime/projects` 创建和编辑可管理的 Project。撤销显式用户授权、等待任务回收使该 Project 的 Task 目录为空后，即可删除。模块声明由所属 Scenario 维护。 |
| 在已注册 Group 上启用具名 Pool 实例及其查询函数 | [Server Pool 实例目录](../../../server_jvm/README.md#projects-and-explicit-rpc-tasks) | 启用控制面 SQLite 后，管理员可在 Worker 页的「Pool 观测与管理」创建 `ANY`、`WINDOW`、`TARGET` 或 `QUALITY` 实例。Server 保存定义并立即更新 Matching，重启后重新加载。调用方还须获得相应 Project 绑定。 |
| 启动装配的 Pool、独立查询、属性索引和反馈绑定 | [Boot 宿主配置](../../../server_boot_jvm/README.md#project-topology)及 [Matching Owner](../../../worker_matching_jvm/README.md#fixed-resource-composition) | 由宿主配置和模块声明装配。宿主的具名固定窗口可与反馈一起启用。动态 Pool 读取的窗口、冷却或质量属性仍需各自的数据来源。 |
| Group catalog 中的事件声明 | [Server Group 准备](../../../server_jvm/README.md#workergroup-and-worker-preparation) | catalog 是声明；不能替代已安装 Handler |
| Java Worker 的数量、事件、属性、inventory | [Simulator JSON](../../../worker_simulator_jvm/README.md#one-configuration-one-entry) | Host 启动装配；数量调整保留已有身份坐标 |
| Android Worker 能力与应用生命周期 | [Android Host](../../../xa-android/README.md) | 由独立应用及 SDK 装配 |
| Batch Checks 的检查项、参数、单价、执行绑定 | [场景配置文件及激活入口](../../../scenarios/batch-checks-jvm/README.md#模块内配置存储) | 保存写入文件，显式激活校验依赖并更新有效 Catalog。重新启动时也读取保存文件。旧 Task 保留创建时的快照。 |
| Messages 应用到 Group 的选择 | [Messages applications](../../../scenarios/message-campaigns-jvm/README.md#worker-供给与装配) | 新建 Task 解析；旧 Task 不随映射改写 |
| 用户、角色、Project 授权与访问密钥 | [Server 用户目录](../../../server_jvm/README.md#user-directory-and-access-keys) | 配置 `xa.mass.control-plane.database-path` 时持久化于独立控制面 SQLite（空库首次从 `xa.mass.users.seed` 导入，请求鉴权全内存快照读）；未配置时由 `xa.mass.users.seed` 文件锁持久化；consumer 首次启动必须显式配置 seed |
| 用户积分 | [Server 账户](../../../server_jvm/README.md#user-credit-accounts) | Server 自有 Redis 账本；与用户目录分开 |
| Task 历史数据库路径和保留时间 | [Server retention](../../../server_jvm/README.md#finite-task-retention) | 配置由 Boot 提供；Runtime 与历史分别到期，保存与清理由 Server/Kernel 分工完成 |
| RPC Result 空闲过期 | [Boot RPC Result 配置](../../../server_boot_jvm/README.md#rpc-result-and-sms-cache-configuration) | 实际 RPC Result 写入刷新整个 HASH 的 TTL；不回收 Item 或 Task |
| RPC 终态 Item 回收 | [Boot 可选回收配置](../../../server_boot_jvm/README.md#rpc-terminal-item-retention-configuration) | 默认关闭；与父级 retention 一同启用后才维护，不因安装或升级而启用 |

consumer 默认启用 Batch Checks 和 Messages，但不自动提供应用、检查项、Group 或 Pool。
使用[两业务组合样例](../../../distribution/server/src/main/dist/examples/consumer-business/README.md)准备有效外部配置。
只用一个业务时关闭另一个；纯平台 consumer 显式将两项 `enabled` 设为 `false`。
缺配置时启动失败，不会自动套用 Preview 演示数据。SMS 继续仅由 Preview 装配。

## 用户密钥与 Worker 凭据

Console 登录和 API 请求使用用户 access key；角色、Project 授权及 Task 所有者决定具体操作权限。
consumer 初次初始化用户目录时须显式指定 `xa.mass.users.seed`。启用控制面 SQLite 后，
用户维护写入数据库。使用文件模式时，可写的 `file:` 用户目录支持页面维护，classpath 目录只读。本地开发公开密钥只用于本地示例，外部部署按
[用户目录合同](../../../server_jvm/README.md#user-directory-and-access-keys)在 Server 停止时准备首个管理员。

运行中通过 Server 管理用户、授权及密钥，变更作用于之后准入的请求；已创建 Task 的归属不变。
签发的新密钥只显示一次，替换或清除后旧密钥不能用于新请求。手工修改目录文件前先停止 Server，
不要绕过它的文件锁和完整文档发布。

Worker 的网关凭据配置属于 [staging ingress 与 SDK 连接选项](../../../distribution/server/src/main/dist/examples/staging-ingress/README.md)，
不使用 Console 的用户密钥，也不将网关凭据当作 Worker 身份。管理员在页面设置的
[连接冷却](../../../server_jvm/README.md#worker-connection-cooldown)是当前 Worker 的动态准入决策，
不修改 Group/Pool 配置；到期或解除后还需独立观察连接及调度状态。

## 数据保留与文件位置

有限 Task 的 Runtime 数据和 Storage 历史使用不同读取入口；用户操作见
[Runtime 与 Storage](../usage/workbench.md#有限任务的-runtime-与-storage)。历史库路径由
[Boot retention 配置](../../../server_boot_jvm/README.md#finite-task-retention-configuration)提供，
应放在可写、可随 Runtime 重启保留的位置，避免放入不可变安装目录。
Runtime 与历史到期都从首次终止计时，读取不会延期；页面展示当前任务的实际时间。

历史库使用 SQLite，备份、旧数据边界和 WAL 处理见
[Server history API](../../../server_jvm/README.md#finite-task-history-api)。旧 JSONL/manifest 目录不会
自动转成新历史库，改路径或 scope 也不会迁移记录。保留策略不负责删除用户或积分账本。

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

先比较“已保存”和“当前生效”的指纹。不同表示有待激活的修改。激活返回 409 时重新读取保存指纹；提示宿主依赖不足时，核对生效的 Group、事件和 Pool/query。两种情况下都可以继续用原有效检查。seed 只初始化缺失的配置文件。

再检查观察的是新 Task 还是旧 Task。旧 Task 保存了检查类型、执行绑定、参数、分组大小
和单价，后续导入与结果解释继续使用旧快照。不能通过编辑当前配置改变已创建任务。

改变窗口长度或进行破坏性资源切换时，按 Owner 使用新 scope 验证。不要自动清理旧
环境或修改在运行实例的锁定配置文件；正常停止后再做明确的离线文件操作。

## 提交前记录什么

记录实际使用的 profile、CLI、配置路径、Redis scope、工作目录和代码/包版本。
日志中的启动坐标和配置指纹可帮助区分环境；不要在工单或共享日志粘贴密码、
完整 Worker payload 或业务结果。
