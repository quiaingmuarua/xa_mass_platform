# 验证：每种证据能说明什么

Status: current proof navigation guide.

先明确要证明的行为，再选择最小且可信的 lane。代码位置、测试名称、CI 配置和一次
成功 run 不是同一种证据；“文档构建通过”也不能说明业务运行正确。
精确 claims/nonclaims 由 [Proof Registry](../testing/proof-registry.md)维护，
命令和 CI 选路由 [TESTING](../../TESTING.md)维护。

日常功能开发在本地和 CI 中取得所需证据，包括真实 Redis、Server／Adapter、
Android 设备和测试网关。认证或公网连接能力的改动也不默认依赖 GCP。
明确的部署或公网验收任务才增加现场证据；普通 PR 不因缺少 GCP 验收而未完成。

## 先分清要回答的问题

同一次运行可以提供三类证据。分别下结论，避免用一个绿色状态代替所有判断。

| 维度 | 关键问题 | 例子 |
| --- | --- | --- |
| 执行正确性（Correctness） | 授权、派发、交付和结果是否满足合同？ | 对照 Worker 资格、实际绑定、Provider 调用与终态回执。发现误派时，即使答案正确也不能把它计作可信的业务成功 |
| 工程性能（Performance） | 给定资源和负载，能持续完成多少工作，代价多大？ | 同时报告计划到达、实际发送、完成吞吐、尾延迟和单位成功执行的 CPU、Redis 成本 |
| 业务评估（Evaluation） | 用户的任务完成了吗？每完成一项要花多少？ | 独立测试决定代码修复是否成功。成本包含失败尝试，缓存命中、Token 和实际副本帮助解释差异 |

例如，模型按正确路由返回了完整响应，但提交的修复没有通过测试。执行合同可以成立，
业务任务仍然失败。若判题器只允许有限语法，还应区分表达式被拒绝和代码执行后答案错误。

### 工程目标和本次测量

先固定代表性的工作负载、资源条件和成功口径，再看当前实现能完成多少。
容量调查可以根据当轮吞吐选择压力点，固定目标则应跨版本保持可比较。
例如，[XA LLM 容量实验](../../xa-llm/acceptance/capacity/README.md#what-is-fixed)
用当轮闭环吞吐的 85% 作为一个压力点，即使每版都通过，也可能掩盖绝对吞吐下降。

以[每秒 1,000 次短流的固定目标](../../xa-llm/acceptance/capacity/README.md#mixed-delivery-nightly)为例，先问发生器能否按时发出，再分别统计入口拒绝、
已受理但执行或响应超时、窗口内成功完成、排空后才完成及结果错误。
区分请求的到达批次与响应的完成窗口，避免把排空期间的成功算作持续吞吐。
发生器跟不上时保留记录，不能据此给服务能力定上限。
实际收到的 HTTP 响应可以包含拒绝或不完整的流，回执核验成功并收到完整终态才计入有效吞吐。

读报告时把四个决定分开。工程目标描述希望承担的负载，实测能力只适用于本次条件，
合入与发布门槛取决于[现有 Gate](../../TESTING.md#ci-gate)，优化优先级还要看业务损失、
风险和维护成本。目标未达成可以是有效的调查结果。错误执行或证据缺失仍按对应 Owner 的判据处理。

## 选择证明

| 要确认的事情 | 首先看哪类证据 |
| --- | --- |
| 算法、参数校验、合法状态、受控并发次序 | focused Owner JVM tests |
| Redis 原子性、精确 fence、实际命令成本 | real Redis Owner |
| HTTP、DTO、Adapter/Worker 协议跨界 | Runtime Boundary 覆盖同一 Worker 的 Messages 与 Responses 互斥交付。Chat Provider 用两个独立 Host 核对同一把 Key 的编码任务、回执与消费。 |
| 解压候选 Runtime 后启动，通过网关接入同批次的 Worker Simulator | [Runtime And Worker SDK Distribution](../testing/proof-registry.md#runtime_distribution) |
| 外部 Java Caller 和 Worker 从候选 SDK 构建，验证 Project 的 Pool 授权及在线 Worker 的自定义 Handler 执行 | [Independent Runtime Consumer](../testing/proof-registry.md#independent_consumer) |
| 活属性变化下真正选中执行的 Worker 与 Host 重启身份保持 | Worker Dynamic Matching（PR 跑 200-Worker 高密度规模，Nightly 跑 1,000-Worker） |
| 已建立故障后的 1k-Worker 命名工作与状态恢复 | Worker Convergence Health（Nightly / 手动） |
| 负载、Worker 收缩、多次重启和资源稳定 | Worker Loaded Recovery |
| Android 进程、原 run Reporter 与设备交互 | Android Host / APK / Emulator 对应阶段 |
| 业务转换、后续回执、多个场景共存 | Scenario composition 与 source/ZIP acceptance |
| 特定环境中的延迟和完成吞吐 | Worker Call Performance |
| 标准 Messages、可选亲和、实际客户端与独立制品 | [按问题选择客户端](../../xa-llm/acceptance/README.md#client-evidence)，区分 [PR、完整手动 Proof](../testing/proof-registry.md#chat_provider) 与单独授权的实际使用 |
| 受控时序下的流式吞吐、资源开销与共享模型竞争 | [本地 Streaming 容量实验](../../xa-llm/acceptance/capacity/README.md)，固定发布组合，手动运行 |
| 源码变化对完整任务、短流吞吐和交付成本的影响 | [Streaming Performance](../../xa-llm/acceptance/capacity/README.md#mixed-delivery-nightly)，独立运行，在固定速率下比较 |
| 实际模型能否完成任务、单位成功成本和缓存读用量 | [XA LLM Hourly](../../xa-llm/acceptance/README.md#quality-and-cost)，按任务和执行分别核对 |
| 文档入口、链接与站点交付 | Docs Contract、文档站构建与访问检查 |
| 某个 Release 在 GCP 是否可用 | 实际安装版本/配置、外部 Worker 与受影响功能的小规模现场验收 |

大场景不自动覆盖小而精确的原子性或异常断言；几千 Worker 的连接成功也不能替代
某个 Handler 真正执行的证据。

## 查看已提交分支的 CI 选路

```powershell
python .github/scripts/explain_proof_selection.py --base origin/main
```

命令根据基线和 HEAD 之间的已提交差异解释选路。PR 使用受测的合并提交与事件基线比较。
本地分支落后于主线时，预览可能多出其他人的修改。未提交改动按[实际影响](../../TESTING.md#selection-decision)选择检查。

先看 `selectedLanes` 和各项 `reason`，再看[所选作业的阶段](../../TESTING.md#reading-the-selected-stages)。
例如，纯说明改动也可能打印 `android_suite=all`。没有选中 `android_emulator`，就不会启动模拟器。
即使显示 `selectedLanes=none`，仍要看 `llm_capacity_checks` 是否交给选路作业执行。

判断一次运行证明了什么，要读具体步骤和回执。只改 Usage 验收入口时，Chat Provider
可以通过而没有执行[跨 Host 修复](../../xa-llm/acceptance/README.md#consumer-repair)。
Runtime Distribution 按改动 Owner 分为 `package`（仅打包配置与一轮 TLS Simulator 真实热路径兜底）、`installation`（加导入与 systemd 安装）、`gateway`（加原始网关代理与吊销重连）和 `all`（合跑 installation 与 gateway，完整手动发版默认走 `all`；500/s RPC 性能归口 Nightly `worker_call_performance`）。
Android Worker Proof 对非 Android 核心调度／Server／Transport PR 选中 `mixed`（单次真实 TLS 混合热路径兜底，不重编 Debug APK），对业务 Demo 改动仅跑对应的 `batch-checks` / `messages`，对 Android 自身或共享基建改动跑 `all`。
核对完整外部交付或公网吞吐时，另查完整路径的[网关与 Simulator 证据](../testing/proof-registry.md#runtime_distribution)与 Nightly [Worker Call Performance](../testing/proof-registry.md#worker_call_performance)。

## Release Preview 的现场证据

本节用于明确的部署、现场诊断或公网验收任务。
[GCP Release Preview](operations/deploy.md#release-preview) 按 Release 推进；普通 PR
只按既有规则选择本地／CI 检查。发版时取发布提交最近一次手动 Proof CI 的当前 attempt，要求必需作业齐全且所有作业均成功。
GCP 消费已发布制品并验证真实部署。

| 已取得的证据 | 可以说明什么 | 不能代替什么 |
| --- | --- | --- |
| CI 通过 | 对应提交、配置和所选 workload 的断言通过 | 制品已发布、GCP 已部署或现场可用 |
| Release 发布 | 固定版本及制品已交付，可核对来源与指纹 | 当前主机已经安装该版本 |
| 服务启动/就绪 | 该进程达到其启动检查条件 | Worker 在线、入池或 Handler 实际执行 |
| API/Worker 执行与结果核对 | 被测任务走通了已记录的真实链路 | 未执行的浏览器操作、Android App 或其他外部环境 |
| 网页交互验收 | 实际操作过的页面、任务步骤和下载可用 | 未覆盖的场景或长期 SLA |
| 有界公网 `diagnostic-passed` | 记录的规模、配置和工作量通过 | 原 15k/10k 完整目标、Server 容量上限 |
| SSH 隔离对照 | 隔离条件下的诊断信息 | 直接公网连接验收 |

主机部署记录分别保留通过、失败、待验收和未覆盖的事实，不把文档更新当成新运行证据。
在部署或公网验收任务中，根据实际部署版本、配置及客户端变化选择现场验收范围；
仓库中的普通改动本身不会启动这项工作。
外部容量调查的当前收尾见[已验规模与排查结论](capabilities.md#external-public-closeout)。
结束一项调查可以保留其完整目标未通过的事实；不要把范围收尾写成原目标通过，
也不要仅因历史失败继续启动已决定停止的实验。
发布准入与等待按 [CI Gate](../../TESTING.md#ci-gate)和[等待规则](../../TESTING.md#long-running-commands-and-ci-waiting)执行。
文档清理保留原始状态与必要证据，完成的调查只保留结论和边界，不产生重跑义务。

## 重构时保留什么

先说清楚用户可能遇到的错误，再用一组正确变化和错误变化检验断言。
以[业务对账](../../xa-llm/acceptance/README.md#persistent-usage)为例，列表换序后，按调用身份仍应能找到原凭证。
如果同一代理商的另一笔调用被打开，或实际实例、实扣金额、钱包记账日有一项不符，验收就应失败。
改版可以替换表格、抽屉和提示语。若用户需要从业务报表进入钱包，仍须在浏览器中核对到达的用户和日期范围。

判断两条证明是否重复，要看它们能否在相同的故障条件和边界发现同一个错误。
可以共用候选 ZIP，同时保留安装、重启和外部消费者各自独立的判断。
验收收敛效果时，分别看等待时间和所有作业用时之和。并行可以缩短等待，重复准备环境仍会增加总开销。
比较前先核对触发方式、所选阶段、测试数据和所用制品。

## 如何审查看似正常的运行

对实现、本地实验和 CI 分别判断功能正确性、工程合理性和证据覆盖。对照实际调用方与成熟实现，沿资源的创建、共享、使用和释放追踪成本。

| 判断 | 要检查的证据 |
| --- | --- |
| 成本随什么增长 | 固定 Host 数看副本扩展，再固定副本数看进程开销。分开空闲与负载、单进程与整组、一次性与逐请求成本。沿热路径核对扫描、复制、锁、I/O 放大及重复机制。 |
| 成功之外还剩多少余量 | 对照计划、提交、执行、有效完成和排空。成功者 p99 会漏掉失败者。[Loaded Recovery](../../integrations/worker-loaded-recovery/README.md#acceptance) 要分别核对连接和执行进展，空闲 HOT 样本无法替代。 |
| 比较是否成立 | 核对提交、触发方式、作业、原始制品与 attempt。比较固定历史基线和近期同条件运行，检查校准、样本覆盖、资源、路径、窗口、分母及失败记录。 |
| 哪些旧证明可以淘汰 | 按[Proof Quality](../../TESTING.md#proof-quality)逐项核对旧验收能发现的错误。新任务或已有的 Owner 测试能在必要边界和故障条件下独立检出同一错误时，就移除重复验收。 |

提高 proof 密度的一个例子是 #317 的[跨 Host 修复任务](../../xa-llm/acceptance/README.md#consumer-repair)。
即使两台 Host 各自都能返回完整的流，第二台接手时仍可能收到损坏的工具历史。
现在首选 Host 忙时，另一台 Host 对应的受控上游会核对上一轮实际读到的文件内容和工具调用标识。
客户端应用修改后，独立的公开测试和隐藏测试再判断修复是否有效。
同一链路上只检查流能正常结束的重复用例可以淘汰。截断编辑流仍有独立价值，
它能检验客户端在参数已收全、终态尚未到达时是否误改了文件。

历史反例分别揭示了不同盲区。[原响应核验](https://github.com/quiaingmuarua/xa_mass_platform/blob/b1c4ed215a8379b846c551cda53c6d9a40408f2c/integrations/worker-call-performance/baselines/2026-09-09-rpc-mainline-attribution.md)
发现 HTTP 速率接近目标仍有大量结果未闭合。[同机对照](https://github.com/quiaingmuarua/xa_mass_platform/blob/b1c4ed215a8379b846c551cda53c6d9a40408f2c/integrations/worker-call-performance/baselines/2026-09-08-baseline.md)
淘汰了 Redis 命令减少但端到端退化的实现。[2026-12-16 Host 调查](https://github.com/quiaingmuarua/xa_mass_platform/blob/b6137ee629960076b38405374867661a37e13848/xa-llm/acceptance/observations/2026-12-16-managed-streaming-capacity/findings.md)
中，1,024 个 Worker 的八个 JVM 空闲线程峰值之和达 3,367。共享资源后，还要用持续流量检验 OkHttp 任务队列竞争。

报告异常时说明影响，区分已证实的缺陷、可能解释和证据缺口。已有数据足够时直接判断，仍有疑点时给出能排除其他解释的最小对照。审查意见不自动改变 Gate。

## 如何读 nightly

### 公网 hourly 和 nightly 各验什么

[Public Runtime Acceptance](../../.github/workflows/independent-runtime-nightly.yml) 在 GCP 上有两个定时作业。读回执时先核对本次实际运行的作业和部署版本。

- 每小时第 15 分运行 [Staging Canary](../../distribution/server/README.md#hourly-staging-canary)。它检查常驻 Worker Group，经预置 raw RPC 通道和 Batch Checks 有限 Task 核对实际执行者与逐项结果，并核对 Batch Checks 的 CSV 和扣费。
- 每天北京时间 02:43 运行[混合验收](../../integrations/independent-runtime/consumer/README.md#public-runtime-acceptance)。runner 提供 Java Worker 和 Android App。唯一符合 restricted 条件的 App 离线时，普通 Task 和发票 RPC 应完成，原 restricted Items 应继续等待。App 以原 Worker ID 恢复后完成这些 Items，调用方核对结果、CSV 和扣费。

手动选择 `mode=nightly` 和 `target=local` 可用发布包跑同一混合验收。`mode=legacy` 手动运行纯 Java 示例。

XA LLM 的 [`Messages verified`](../../xa-llm/README.md#turn-evidence) 记录早于最终 HTTP 写出。核对平台回执后，还要分别检查客户端收到的终态和任务结果。

[XA LLM Hourly](../../.github/workflows/xa-llm-hourly.yml) 是独立工作流，启用后计划每小时第 37 分触发。
按实际事件、UTC 时段和 `summary.json` 的 `runStatus`、`stage`、`evidenceStatus` 区分跳过、中断和完成。
对实际执行的批次，先用 `mode` 区分受控演练和真实调用，再从 `taskOutcome`、`flash` 和 `reference`
按任务 ID 关联明细。核对任务分布、判题版本、价格版本及用量覆盖后再比较成本。
缺失时段不能补作成功样本。详见[报告读法](../../xa-llm/acceptance/README.md#interpret-a-report)。

### 场景、性能与恢复 nightly

[XA LLM Streaming Performance](../../.github/workflows/xa-llm-streaming-performance.yml) 启用后计划在北京时间 05:23 运行。
从 `summary.md` 核对 400 份混合供给的有效并发、完整任务成功率和独立短流吞吐。
两项实验都限制 Runtime 为 2 核、4 GiB，仅在验收进程中将每个 Task 每轮批量设为 200。
主档固定每秒 30 个任务，按有效结果做一次补测。短流逐窗核对每秒 1,000 个有效响应，同时查看预热与尾段拒绝。
从 `cases.jsonl` 和 `timeline.jsonl` 区分拒绝、积压与交付失败。测量有效但性能未达标的运行也会保留脱敏证据。
按 `run-record.json` 的负载版本、环境和资源预算判断可比性。

[Scenario Nightly](../../.github/workflows/scenario-nightly.yml) 从源码构建 Preview，验证 Batch Checks 在每组 1,000 个 Worker 下的匹配与扰动，以及有限 Task 的保留与清除。

性能 nightly 在固定环境执行 open-loop 和 saturation。open-loop 观察指定到达率下的
响应与最终结果；saturation 在深 backlog 中测窗口完成吞吐。
读取时一并核对 commit、环境、配置 hash、measurement/lane 版本、状态分布和重复次数。
详见[能力页](capabilities.md)及
[Performance Owner](../../integrations/worker-call-performance/README.md#trend-and-ab)。
趋势分析会标出可疑变化，信号本身不使作业失败。区分缺少可比历史、主机校准异常和已比较后未发现异常。

Loaded Recovery 则在规定的 Worker 数量、故障和重启次序下验证完成与资源稳定。
它不寻找系统最大容量，也不提供持续无限时长的 SLA。
公网 Performance 在 `main` 手动选择
`external` 时运行；[限期七日观测](../../integrations/worker-call-performance/README.md#seven-date-external-observation)
已结束。

## 记录结论

报告应明确：检查命令、被测 commit/工作区、实际环境、执行结果、产物位置和没有覆盖的边界。
CI run 只属于它的被测 commit；新代码或不同配置不能沿用旧通过结论。

测试使用独立 `test_*` scope，并只清理该精确 scope。执行前阅读
[Shared Infrastructure](../../TESTING.md#shared-infrastructure)，不复用生产数据，
不通过重试失败 case、扩大样本或修改阈值来制造“通过”。
