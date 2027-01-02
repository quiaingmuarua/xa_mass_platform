# 接管、部署与运行

Status: current deployment navigation and operating guide.

已有环境从[接管入口](#release-preview)开始；本地体验使用[源码启动](#从源码启动)，
新安装使用[标准 Linux 交付](#标准-linux-交付)。本页说明操作路线，实际安装与健康状态需在授权的环境任务中核对。

## 认识运行环境

```mermaid
flowchart TD
    U["用户 / Console / API 客户端"] -->|"Bearer 访问密钥"| A["管理 HTTPS 入口"]
    A --> R["Runtime：Server / Kernel / Matching / Adapter"]
    W["外部 Java / Android Worker Host"] -->|"按组认证 / WSS"| G["Worker HTTPS 入口"]
    G --> R
    R --> D["Redis：运行状态与结果"]
    R --> H["PostgreSQL 17：平台与应用业务数据、有限 Task 历史和用量"]
```

Server 与 Worker Host 独立运行。环境提供 PostgreSQL 和 Redis，独立 Worker Host 无需数据库连接。
同一 Redis scope 只允许一个 Server 启用 Pacer。网关、Runtime 与 Host 的进程恢复各有自己的服务管理。

| 形态 | 用途 | 操作前提 |
| --- | --- | --- |
| `consumer` profile | Batch Checks／Messages 与外部 Host | 两业务默认启用，需有效外部业务及资源配置；不自动启动 Worker |
| `default` profile | 普通平台 | 不预置 Adapter、Group 或业务 Worker |
| `preview` profile | 三场景本地体验 | 源码启动器可管理 Server、Adapter 和 Java Simulator |
| Release Preview | 按 Release 推进的长期真实环境 | 是环境用途，不是 profile；消费发布 Runtime 与外部 Worker，不要求 Preview ZIP |

配置输入和只启用部分业务的方法见[配置归属](configuration.md)。

## 标准 Linux 交付

先取得目标 Release 并独立核对 ZIP 摘要。在解压目录阅读随包的
[DEPLOY.md](../../../distribution/server/src/main/dist/DEPLOY.md)，使用
[配置模板](../../../distribution/server/src/main/dist/templates/deployment.yaml)填写部署坐标、能力和秘密文件引用。
单机需要 Java 21、systemd、Nginx、PostgreSQL 17 和 Redis。部署阶段可以离线执行。

```sh
./xa-mass deploy --version "$VERSION" --config /etc/xa-mass/deployment.yaml --dry-run
./xa-mass deploy --version "$VERSION" --config /etc/xa-mass/deployment.yaml
./xa-mass status --config /etc/xa-mass/deployment.yaml
```

在已安装环境先从[随包接手指南](../../../distribution/server/src/main/dist/DEPLOY.md#agent-handoff)读取 `status`。已有未完成操作时按原包继续。新操作读取 `--dry-run` 的 `ready` 和 `requiredInputs`。需要本次业务参数时，按明确授权填写 `inputTemplate`，用 root 独占的 0600 文件传给 `--inputs`。确认已进入操作记录后，换一台运维机也可以只用目标包和原配置继续。

`VERSION` 取已核验的版本标签。首次空库显式准备管理员。旧存储须先按
[停机导入](../../../distribution/server/POSTGRESQL.md#offline-import)完成核对。接管后仅使用 PG。
同版本健康重跑保留 PID、授权和业务数据。中断时核对原操作和实际运行状态，修正问题后重跑原命令。
版本和配置冲突、运行权不明或恢复点不完整时保留现场。无需手工清日志或清 Redis。

`pending_acceptance` 表示普通流量仍关闭。管理员通过受限来源配置应用，
Worker 保持原认证。实际消费需独立授权。工作台和持久化调用证据通过后才开放入口。

## Release Preview

启用 XA LLM 时，在部署配置中设置 `applications.llm.refresh-model-reference: true`。
每次新版本切换前核对[参考目录](../../../xa-llm/deployment/README.md#usage-storage)的日期和文件摘要，切换后检查模型库与新调用估值。旧用量按原快照保留。

GCP 是长期 Release Preview 环境，用于固定版本的真实部署与小规模使用验收，不承担客户生产 SLA。
日常代码任务在本地与 CI 验证后以 PR 交付；明确的环境任务才包含部署、现场诊断或公网验收。
GitHub CI 负责构建与 proof，主机消费已发布制品，不构建源码或重复完整 CI。

### 接管现有环境

**先查现场，再确认本次操作。** Runtime 主机 `/etc/xa-mass/OPERATIONS.txt` 顶部只维护长期入口、配置和凭据位置、域名、外部 Host 边界、验收成员与供给候选、GitHub Environment 名称。这些信息变化时再更新，保留历史记录。每次操作在同目录的 `operations.log` 记录开始时间、结果和已有的操作 ID。只做预检时明确记录未切换。无需反复抄写版本、PID、连接数或 GitHub 变量值。

1. 从已核验的目标包运行 `./xa-mass status --config /etc/xa-mass-v5/deployment.yaml`。先读 `incomplete` 和 `operationId`。如有未完成操作，按[随包接手指南](../../../distribution/server/src/main/dist/DEPLOY.md#agent-handoff)核对原操作、systemd 执行状态和恢复点。运行中的部署由目标机继续执行。`sent_or_unknown` 只查原回执，禁止补发。
2. 核对部署标识、安装与运行版本、完整提交、制品指纹、配置路径、数据库绑定和 Redis scope。历史交接卡与现场不同，分别查下表中的权威来源。只有专项核对才用 `status --details` 复验存量回执。
3. 新升级按[随包预检命令](../../../distribution/server/src/main/dist/DEPLOY.md#install-or-upgrade)运行 `deploy --dry-run`。先解决配置和供给差异，保持原服务在线。

#### 停服前一次确认

集中询问尚未获准的事项，逐项决定。预检成功退出时仍要检查 `ready`。

| 确认事项 | 从哪里取值与如何处理 |
| --- | --- |
| 变更范围 | 用 `installedVersion`、`targetVersion`、`databaseAction` 和 `plannedChanges` 说明版本、迁移、重启和入口影响。 |
| 本次业务输入 | 以 `requiredInputs` 和 `inputTemplate` 为准。列出本版所需单价、验收成员 ID、是否新建、用户组、渠道、各入口的模型和次数上限，说明上游成本、钱包影响与凭据清理。验收配置和旧回执不能授权本次调用，充值或购买须单独授权。 |
| GitHub 同步 | 事先明确是否允许在升级成功后更新下述四个值。仅获升级授权时保留只读比对。 |

等待决定后先复查 `status`。如操作已启动，接续原操作和已记录的决定。尚未启动且现场可能已变化时重新预检，只将仍匹配的决定填入新模板，范围变化的部分重新确认。自动验收由目标机通过本机 HTTPS 完成临时成员启停、授权、两次调用、回执和清理。未启用自动验收时按随包手工确认入口执行。

#### 恢复入口后核对版本

确认 `traffic` 已开放，从外部核对 HTTPS 可达性。在运维端读取 `release-preview-load` 当前值，与已完成操作的 `installedVersionBinding` 比对。仅在已获授权时更新差异并回读。目标机不保存 GitHub 写权限。

| GitHub Environment 字段 | 实装依据 |
| --- | --- |
| `INSTALLED_RELEASE_TAG` | `tag`（带 v） |
| `INSTALLED_RELEASE_COMMIT` | `gitCommit`（完整提交） |
| `INDEPENDENT_DEPLOYMENT.version`、`INDEPENDENT_DEPLOYMENT.gitCommit` | 在原 JSON 中仅替换 `version`（不带 v）和 `gitCommit`，核对其余字段不变。 |

若部署已完成而同步中断，重新读取现场和 GitHub，仅续办未完成的同步。保留 canary Task、Worker 和 Performance kit 各自的绑定。Hourly、Nightly 和 Performance kit 独立运营，普通交付不等待其下一次调度。另见[公网巡检](../../../distribution/server/README.md#hourly-staging-canary)。

#### 现场证据与权威记录

| 现场对象 | 按变化范围取得的证据 |
| --- | --- |
| Runtime | 主机管理地址、两个 HTTPS 域名、Runtime 和 Ingress 单元、部署配置路径、Release 标签及完整提交、当前操作与恢复点 |
| 两台独立 LLM Host | 分别列出管理地址、Host Key、LLM 服务单元、JAR 摘要、状态文件、启用容量、Manager 要求和同机其他服务。核对需要替换的组件，兼容的 Host 可以保留 |
| 普通验收成员 | 记录批准的账号或开通方式、用户组、渠道和测试模型，区分登录 Access Key 和个人 API Key。按目标包 `examples/xa-llm/README.md` 完成准备和回收 |
| 常驻供给 | 在 `acceptance.worker-groups` 声明 `persistent-workers` 和 `staging-java-workers`。按需提供独立的已审核清单。核对 `standingWorkers` 中的最小容量、身份摘要和采样范围，保留升级前已有的离线差异。实际任务由独立获准的巡检验证 |

| 权威记录 | 用途 |
| --- | --- |
| GCP `/etc/xa-mass-v5/release.json` | 已安装 Runtime 版本、完整提交、JAR 和交付内容指纹 |
| GCP `/etc/xa-mass-v5/deployment.json`、`deployment-operation.json`、`operations.log` | 最近完成的安装和验收、未完成操作及部署日志 |
| GCP `/etc/xa-mass/OPERATIONS.txt`、`operations.log` | 长期入口、凭据位置、操作约定与历史执行摘要。未完成操作以部署工具的当前状态为准 |
| XA LLM 资源机（GCP Reference 和 LLM Lab） | 分机核对 `/opt/xa-mass-llm-worker/manifest.json`、`/etc/xa-mass-llm-worker/worker.json` 与 `/run/xa-mass-llm-worker/status.json`。状态文件只提供本机观察，另查 Runtime 核验的连接 |
| Ali `/var/log/xa-mass-consumer/OPERATIONS.txt`、`operations.log` | 常驻 Host 安装、服务、当前问题和操作记录 |
| Ali `/var/lib/xa-mass-performance/runs/<RunID>/` | 原 campaign 的私有收据、进程与结果，供接回同一 Run |

首次 PG 切换后使用 `xa-mass-v5.service` 和 `xa-mass-v5-ingress.service`。原路径下的 v4 安装记录和旧数据只用于追溯，不能启动第二个 Runtime。

v5.0.0 在本机 systemd 255 下通过服务覆盖文件提供 `0400` 临时凭据。升级到已内置该处理的版本时，在停机期间核对并移除旧覆盖文件，检查实际生效的单元、私有权限和原始密钥连续性。不要修改密钥或用新密钥替代。

本地 `build/deployments` 只是副本，不能成为新 checkout 的唯一交接来源。
仓库不复制完整线上状态或凭据。读取运维说明不需要读取或输出其中指向的秘密文件。

接管未结束的操作时使用原操作对应的版本和恢复点。新升级按目标制品合同进行。
历史版本记录仅用于查证当时的行为，不能据此关闭当前功能。

### 接管 XA LLM

**当前验收要求**　平台账号用于登录和管理。成员通过个人 API Key 在所属用户组的授权范围内选择渠道。远程 Worker 使用供给用户的 Access Key 接入，推理渠道另行核准。保留登录用户和用户组，旧授权和旧个人 Key 按[目标版本的离线迁移约定](../../../xa-llm/deployment/README.md#retiring-legacy-personal-access)核对。

| 阶段 | 判断依据 |
| --- | --- |
| 切换前 | 按[升级与验收操作](../../../distribution/server/README.md#external-host-handoff)运行预检，将 `applications` 与实际目标逐项比对。遇到旧供给、缺失开关或配置漂移就停止，按[渠道切换](../../../xa-llm/deployment/README.md#cut-over-a-host)处理。 |
| 切换后 | 管理员能查看用户组、成员归属和已配置的供给。启用远程管理时再核对 Manager 的实际响应。普通成员能签发、发现、调用、查看用量和撤销临时 Key。核对本次启动后的 公开 Messages 的 JSON 与 SSE 两条独立回执。 |
| 结束 | 任一功能无法操作、证据不足或缺少实际调用授权，均保留待验收状态及恢复点。验收通过后再归档和清理。 |

首次 PG 切换启用 `acceptance.verify-after-restart`。同一部署命令先核对两次调用的实时回执和已落库明细。收到 `RESTART_VERIFICATION_REQUIRED` 后，保持入口受限，撤销并核实临时个人 Key，按实际服务名重启 Runtime。复核原 Worker 身份和连接后重跑原命令。工具核对新的运行身份、原两条历史明细及资源清单，只读复验，不重复调用模型。

| 部署单元 | 核对范围 |
| --- | --- |
| GCP Runtime | Console、Messages 推理入口、模型目录及用户准入、Matching、Pacer 和受信 Worker 入口 |
| GCP Reference Host（`test-mmccuu2`） | 独立 Host 及两个回环 Qwen3 Provider，核对模型进程、各自的并行额度与实际副本 |
| LLM Lab Host | 独立 Host，分别核对直连资源和经 Magpie 接入的资源。保持同机 Simulator 的服务及凭据独立 |

两台资源机分别管理 `xa-mass-llm-worker.service`，主动向 `workers-staging.xamass.net`
发起 HTTPS Prepare 和 WSS 连接。按[部署说明](../../../xa-llm/deployment/README.md)核对接入模式与版本配对。
先汇总各机副本 ID，再比对 Runtime 已核验连接、`chat.models` 和本轮执行回执。
脱敏记录用 Worker UUID 文本的 UTF-8 字节计算 SHA-256，不带换行。

更改角色、Project、用户组或渠道授权时，一起核对既有调用者和[受限 Hourly 身份](../../../xa-llm/acceptance/README.md#operating-hourly)。
核对 `chat.use`、`chat` Project、启用的用户组和个人 Key 的实际渠道选择。模型发现、Worker 在线和请求成功分别取证。
检查定时作业不需要向 CI 提供主机、管理员或供应商凭据。

[历次公网验收](../../../xa-llm/acceptance/README.md#public-deployment-evidence)记录当次结果。以上部署单元以现场清单为准。推理供给和管理能力分别验收，不从渠道审批推算 Manager 的数量或管辖范围。

### 四种版本分别核对

| 组件 | 从哪里确认 | 对其他组件的影响 |
| --- | --- | --- |
| Runtime | `release.json` 与实际安装、`INSTALLED_RELEASE_TAG/COMMIT` | 发布新版本不会自动升级主机 |
| 常驻 Worker Host | Host 安装记录、配置与 inventory | 不跟随 Actions 或 Runtime 自动替换 |
| 按需 Performance kit | `PERFORMANCE_KIT_RELEASE_TAG/COMMIT` 与本轮 manifest | 与目标 Runtime 分别固定，不表示任意版本兼容 |
| 入口 renderer | `deployment.json` 最近一次入口变更的 Release／commit／SHA、生成配置指纹 | 单独更新 renderer 不应把 Runtime 重标为其版本 |

接管旧环境时核对当时实际生效的 renderer。采用标准安装后，入口工具与目标 Runtime 随同一制品交付。
当前 staging 的 Nginx 使用独立配置，执行 `nginx -t -c /etc/xa-mass-v5/ingress.conf`。配置内已声明 `www-data`。续期钩子只重载 `xa-mass-v5-ingress`，保留旧配置供追溯。

具体兼容与数据处理采用[目标 Release 契约](../../../distribution/server/README.md#xa-mass-server-runtime-distribution)（历史版本契约见 `distribution/server/RELEASE-*.md`）。
已结束升级和测量的摘要见[带日期的证据](../capabilities.md#external-public-closeout)，不是实时状态表。

### 访问与凭据

以下是脱敏入口；环境任务开始时仍需与主机记录核对：

| 入口 | 地址或位置 |
| --- | --- |
| 管理网页/API | `https://staging.xamass.net` |
| Worker Runtime | `https://workers-staging.xamass.net` |
| 授权后的 SSH 管理 | `root@136.85.101.232`，使用已有私有凭据 |
| Ali consumer | `release-preview-load` Environment 的 `CONSUMER_SSH_HOST`；campaign 账户为 `xa-mass-performance`，管理入口以私有运维记录为准 |

管理员和普通用户在 Console 输入自己的访问密钥，程序调用传 `Authorization: Bearer <access key>`。
Runtime 用户目录决定角色、Project 授权与 Provider 资格。XA LLM 的推理组和管理组都使用 Provider 接入。其他业务的 Basic 组保持独立。内置 `xak_dev_*` 密钥仅供本地体验。

通过 Console／API 管理用户、授权与密钥。Server 将用户目录变更写入 PostgreSQL。旧用户目录仅作为离线迁移输入。
首次管理员初始化、文件权限与密钥保管见[公网接入](#公网接入)和
[用户目录 Owner](../../../server_jvm/README.md#user-directory-and-access-keys)。

## 日常使用与观察

1. 登录被授权的管理入口，核对当前用户及 Project。页面缺少业务时先查生效 Catalog 和 Scenario 装配。
2. 按 [Batch Checks](../usage/batch-checks.md)、[Messages](../usage/messages.md)或[任务工作台](../usage/workbench.md)操作。
   选择已安装的能力；用少量已知答案核对输入、费用（如适用）、执行结果和导出。
3. 保留原 Task ID、messageId 和 requestId。未确认操作先核对／继续原操作，不另建请求掩盖未知结果。
4. 结果已释放时使用显式 Storage 历史入口；RPC 消费与回收遵循另一套规则，见[数据归属](configuration.md)。

| 观察层 | 观察入口 | 可以确认什么 |
| --- | --- | --- |
| 服务 | 主机服务／日志、`/actuator/health/readiness` | 服务达到就绪条件，不保证有可执行 Worker |
| 连接 | Runtime Workers 的已知 Group／Worker 详情 | 当前网络投影；有界列表不能证明全量在线 |
| 能力与资格 | 实际 `platform.worker.events.snapshot`、Group 资源和 Properties | 安装了什么、能否满足业务选择；连接与调度资格不同 |
| 业务闭环 | 已知 Task／messageId 的状态、结果及导出 | 本次实际工作与答案；不能推广为整个环境长期健康 |

长期 Host 负责正常接任务，systemd 负责进程恢复；常驻 Worker 不持有业务调用账号的密钥，
不定时提交验收任务。小规模检查使用独立消费者的一轮
[finite round](../../../distribution/worker-simulator/README.md)，或目标版本指定的业务步骤。

## 排障与恢复

先从[按现象排障](troubleshooting.md)定位。涉及接入冷却时，分别核对冷却记录、
网络连接、调度 PAUSE 与 Pool 资格，不能用其中一个状态推定另外三个。

维护重启后，Host 进程存活不保证 Worker 已恢复。先读取实际 runtime 状态与已知身份：
若 desired RUNNING 而 runtime STOPPED，按目标版本说明使用现有可信 Lab 的显式 start，
再独立确认原身份恢复；不要生成新 inventory、修改重试预算或把手工恢复记为自动恢复。
原始错误、未知请求及未确认 cleanup 均保留，交给开发者的证据格式见排障页。

## 变更与验收

变更 Batch Checks 时，核对保存指纹和激活后的有效 Catalog。只有明确获准执行任务时才核对新任务结果和扣款。宿主资源变更按对应部署步骤验收，详见[配置说明](configuration.md)。
部署前明确目标 Release、要改的组件、数据／scope 处理和验收范围，读取当前未结束操作。
版本特有步骤随 Release 审查，主机执行时不临场设计兼容层或数据迁移。

对采用标准交付的环境使用[同一条部署命令](#标准-linux-交付)。此前版本现场沿用其发布合同，
先完成未结束操作。维护期间保留原始故障与恢复点，不清理其他程序或 scope。
服务运行账号应可读取已发布程序，数据库密码与主密钥分别保管。
部署工具在必要的变更前关闭普通入口，核对运行者退出、Usage 写入状态和归档情况，
并保存带迁移身份的 PG 恢复点。数据库备份不覆盖 Redis、独立秘密和远端 Host。
程序回退只允许兼容版本复用当前业务数据。

通过[正式发布入口](../../../distribution/server/README.md#release-operations)核对版本、完整 Proof 和发行结果。核对目标制品、权限和供给，
常规升级复用目标机报告。CI 和目标机共用[普通成员调用](../../../xa-llm/acceptance/member_calls.py)。
目标机核对实际入口、授权渠道、执行终态、持久化回执和临时权限回收。应用的计价、扣费、
客户关系和迁移结果由开发与发布前验证覆盖。外部 Worker 有限任务和浏览器全旅程由发布前验证或独立获准的专项操作覆盖，
分别记录通过、失败、未覆盖与待验收。恢复点有自己的保留期。

GCP `/docs/` 随安装制品发布。更新仓库或主机外置说明不会更新包内网页，文档随下次正常 Release 交付。

### 从含 SMS Reception 的 Preview 升级

从外置配置移除 `sms` Project、`sms-reception` Pool、`worker.sms.available`、相应 refill 目标、`extension.worker.sms.number.lease`、`xa.mass.sms` 缓存配置，以及网关和 Simulator 的收码入口。保留其他业务的 `demo-sim` Group 和 Worker 身份。停止旧 Runtime 后再在同一 scope 启动新版本，每个 scope 同时只运行一个 Pacer。已提交的号码请求不迁移、不重放。历史服务自有 Task 不转为 raw；升级不清理 Redis、PostgreSQL、用户目录或 Worker 文件。已发布版本沿用各自的安装合同。

### RPC 终态数据保留

包含此能力的版本默认关闭 RPC 子开关；启用需同时开启既有 retention 总开关。
目标 Release 决定启用值和验收步骤，当前配置字段见
[Server RPC retention](../../../server_jvm/README.md#rpc-terminal-item-retention)。

默认时间配置为终态 1h 后释放输入、24h 后清理输入／Result／Score，包含尚未消费的 Result。
只处理有合法 raw 归属、OPEN 且观察为 parked 的 RPC Task；ACTIVE、有限 Task、服务自有 RPC 和其他 scope 不适用。
维护受预算与空闲机会限制，不是到点立即删除，也不生成 PostgreSQL 历史。
旧调用过期后不自动重放，新业务使用新 messageId；停用只停止未来删除，不能恢复数据。
观察扫描、匹配、删除、跳过与错误，以及实际内存，不以 key 数或 RSS 必须归零判断通过。

## 从源码启动

第一次本地体验见[快速启动](../quick-start.md)。在[数据库初始化](../../../distribution/server/POSTGRESQL.md)时绑定 Redis scope，
日常启动复用已配置的 PostgreSQL 和 Redis。下面的示例使用 `guide_preview`。

```powershell
python run_local_runtime.py --profile preview --work-dir .runtime/guide-preview --redis-scope guide_preview
```

本机按终端输出的 `http://127.0.0.1:<端口>/` 和同源的 `/llm/` 使用两个工作台。
此权限仅随[本地启动器](../../../distribution/server/PREVIEW.md#console-chat)生效。
公网 Release Preview 使用部署配置指定的 HTTPS 门户，禁止把本地开发端口转发到公网。

退出后数据库与 scope 保留。Task 自身的到期规则仍生效。
Redis、端口、工具与全部参数由[源码启动 Owner](../../../distribution/server/README.md#source-launch)维护。

## 从发行包启动

Runtime 和 Preview 均需 PostgreSQL 17 与 Redis。首次安装按[数据库指南](../../../distribution/server/POSTGRESQL.md#provisioning)配置部署标识、数据库角色和绑定的 scope。
已有安装按[升级与恢复合同](../../../distribution/server/POSTGRESQL.md#upgrades-and-recovery)核对版本和恢复点。
| 交付物 | 如何使用 |
| --- | --- |
| Runtime ZIP | 用随包命令安装 Server、Adapter 和前端，见[标准 Linux 交付](#标准-linux-交付) |
| Preview ZIP | 额外包含独立 Java Host 与有限启动器；新目录安装 requirements，运行 `python run_preview.py`，不使用源码 `--build`，见 [Preview delivery](../../../distribution/server/PREVIEW.md#archive-delivery) |
| Worker Simulator kit | 外部 Java Host 与独立有限验收命令，固定发布版本；见 [kit](../../../distribution/worker-simulator/README.md) |

本地 Preview 复用已初始化的部署和工作目录。
真实 consumer 使用[两业务配置样例](../../../distribution/server/src/main/dist/examples/consumer-business/README.md)；
只启用一种业务或普通平台时显式关闭不需要的 Scenario。

### 公网接入

`deployment.yaml` 声明管理和 Worker 两个 HTTPS 入口，随包命令复用[入口规则](../../../distribution/server/src/main/dist/examples/staging-ingress/README.md)生成并核验 Nginx 配置。内部 Adapter API、PostgreSQL 和 Redis 不对公网开放。
先准备证书、私有 Worker 凭据和宿主 Group／Pool 配置，再执行部署预检。
全新环境的首个管理员在停止 Server 时初始化，密钥只私下交付，存储 SHA256 而不把明文写进仓库／日志。
具体文件格式和签发流程见[用户目录](../../../server_jvm/README.md#user-directory-and-access-keys)。

Java Host 配置 HTTPS `runtimeApiBaseUrl` 和私有 `gatewayCredentialFile`，后者相对主配置文件解析；
读取失败不回退匿名连接，更换凭据需明确重启 Host。使用独立 kit，不用本地 Server 启动器接远端。
Android 沿用[静态构建、安装和私有凭据注入](../../../xa-android/README.md#public-runtime-connection)。
SDK 凭据只发送给认可的 HTTPS/WSS authority；公网连接不依赖 SSH 隧道或 ADB reverse。

Provider 模式使用平台签发的用户 access key。在用户管理页为供给账号开启 Provider，并在
Server 和 Worker 网关配置相同的独立 Group。消费账号使用自己的 Project 授权。
两个外部 Java 应用的接入和回执核对见[独立消费示例](../../../integrations/independent-runtime/consumer/README.md)。

已绑定可用外部身份时，清除平台密钥只拒绝该密钥的后续请求。要停止账号全部新增使用，请在用户管理选择停用账号。
部署工具会核对工作台实际开放的登录方式，即使未启用外部登录也会检查空列表。该检查不访问第三方，也不能代替真实登录验收。
浏览器登录配置、回调地址和应急入口见[随包说明](../../../distribution/server/src/main/dist/DEPLOY.md#browser-login)。
删除 Worker 网关凭据主要拒绝新接入，
撤销已有连接还需实际关闭连接，不能把 Nginx reload 当作已断连。

### 外网观测入口

按需测量使用现有 [External Performance](../../../integrations/worker-call-performance/README.md#external-actions-execution)，
复用同一 consumer；按 Run ID 接回原任务，不因未知状态重新提交 workload。
2026-11-20 至 11-26 的一次性七日定时窗口（`external-10k-20261120`）已结束并退役其过期日程文件，
其历史记录与[日期准入规则](../../../integrations/worker-call-performance/README.md#seven-date-external-observation)保留供追溯；
七个日期不保证七次成功，缺席不补跑。日常公网验收由 [Public Runtime Acceptance](../../../TESTING.md) 调度，每小时检查常驻 fleet 的 RPC 与 Batch Checks，夜间由 runner 提供 Java 与 Android Worker，在一个 App 离线和恢复期间核对原任务、结果与扣费。

升级 Runtime 时同时检查保留的消费者版本：4.8 起移除了旧 RPC prepare 接口，
旧 Performance kit 4.4.4 不能继续启动。按
[消费兼容约定](../../../integrations/worker-call-performance/README.md#external-actions-execution)
选择兼容 kit，分别固定其 Release／commit，并在私有部署配置中填写两个已预配的
`rpcTaskIds`；已有有效 Task 可继续使用，无需清 Redis 或升级常驻 Host。
首次 Actions 本地预检只检查已声明的兼容性；原 Run 的接回、停止和失败收集仍沿用
其原始记录，不因当前 pins 改变重新提交。仓库修复或发布新 kit 不代表这些运维步骤已执行。

扩大连接规模时，还需按 [Boot Report 预算](../../../server_boot_jvm/README.md#report-ingress-budget)
核对集中启动／退出的证据入口。consumer 默认的 1,000 条每 lane 预算不能据此视为
10k 同时退出的预算。配置生效后除核对物理连接撤销，还应独立确认该轮已知身份的
调度证据收敛，并记录队列拒绝／提交错误；仅 case 通过或清理时网络投影为空不替代这项核对。
受控维护保留常驻 Host 的 inventory 与身份；常驻 Host 配置应显式设置覆盖常规 Runtime 重启耗时的
有界 `reconnectPolicy`（例如 `60 × 2000ms`，避免默认 `20 × 500ms` 预算在 ~15–20 秒重启中被耗尽）。
若 SDK 仍已耗尽重连预算，使用既有 Lab 显式恢复，并分别记录自动重连和人工恢复。

旧公网 Loaded 调查已结束，结果见[能力摘要](../capabilities.md#external-public-closeout)。
本地 Loaded Nightly 和包内交付检查保留原职责，不从旧记录重新启动公网调查。

## 停止与保留

真实环境按其服务管理与操作记录停止指定组件，先明确哪些数据和身份需要保留。
本地启动器使用 Ctrl+C 并等待自有进程退出、ADB 映射恢复；不按进程名批量结束其他服务。
异常退出依据本次运行目录中的 PID、端口与 scope 核对残留。

保留部署身份、Redis scope、独立密钥和 Worker inventory。更换程序与恢复数据库分别核对，
见[升级和恢复边界](../../../distribution/server/POSTGRESQL.md#upgrades-and-recovery)。
只清理明确拥有的临时 `test_*` scope；正常运维不以清空数据库或更换请求 ID 处理故障。
