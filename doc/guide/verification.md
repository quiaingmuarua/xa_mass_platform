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

以[每秒 1,000 次短流的固定目标](../../xa-llm/acceptance/capacity/README.md#fixed-rate-challenge)为例，先问发生器能否按时发出，再分别统计入口拒绝、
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
| HTTP、DTO、Adapter/Worker 协议跨界 | Runtime Boundary |
| 解压候选 Runtime 后启动，通过网关接入同批次的 Worker Simulator | [Runtime And Worker SDK Distribution](../testing/proof-registry.md#runtime_distribution) |
| 外部 Java Caller 和 Worker 从候选 SDK 构建，验证 Project 的 Pool 授权及在线 Worker 的自定义 Handler 执行 | [Independent Runtime Consumer](../testing/proof-registry.md#independent_consumer) |
| 活属性变化下真正选中执行的 Worker 与 Host 重启身份保持 | Worker Dynamic Matching（PR 跑 200-Worker 高密度规模，Nightly 跑 1,000-Worker） |
| 已建立故障后的 1k-Worker 命名工作与状态恢复 | Worker Convergence Health（Nightly / 手动） |
| 负载、Worker 收缩、多次重启和资源稳定 | Worker Loaded Recovery |
| Android 进程、原 run Reporter 与设备交互 | Android Host / APK / Emulator 对应阶段 |
| 业务转换、后续回执、多个场景共存 | Scenario composition 与 source/ZIP acceptance |
| 特定环境中的延迟和完成吞吐 | Worker Call Performance |
| XA LLM 的模型匹配、取消、真实推理与独立制品 | [Chat Provider 和发布消费](../testing/proof-registry.md#chat_provider)，按 PR 与完整手动 Proof 区分 |
| 受控时序下的流式吞吐、资源开销与共享模型竞争 | [本地 Streaming 容量实验](../../xa-llm/acceptance/capacity/README.md)，固定发布组合，手动运行 |
| 源码变化对短流派发、交付和成本的影响 | [Streaming Performance](../../xa-llm/acceptance/capacity/README.md#fixed-rate-challenge)，独立运行，在固定速率下比较 |
| 实际模型能否完成任务、单位成功成本和缓存读用量 | [XA LLM Hourly](../../xa-llm/acceptance/README.md#quality-and-cost)，按任务和执行分别核对 |
| 文档入口、链接与站点交付 | Docs Contract、文档站构建与访问检查 |
| 某个 Release 在 GCP 是否可用 | 实际安装版本/配置、外部 Worker 与受影响功能的小规模现场验收 |

大场景不自动覆盖小而精确的原子性或异常断言；几千 Worker 的连接成功也不能替代
某个 Handler 真正执行的证据。

## 查看已提交分支的 CI 选路

```powershell
python .github/scripts/explain_proof_selection.py --base origin/main
```

它比较 `origin/main...HEAD`，解释已提交分支改动会选哪些 proof，不运行这些 proof，
也不包含暂存、未暂存或未跟踪文件。未提交改动仍按
[Selection Decision](../../TESTING.md#selection-decision)选择受影响 Owner 检查和必需边界证明，
不能以 `selectedLanes=none` 判断工作区无需验证。
Proof Gate 要求被选中的 lane 成功、未选中的 lane 正确跳过；不能用局部检查
声明整个 gate 已通过。

纯说明改动使用 Docs Contract 与站点检查；修改构建、打包或执行行为时，
仍按既有 claim-based 路径选择对应检查。文档站不新增第二套运行时正确性体系。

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

## 如何读 nightly

### 如何审查看似正常的运行

CI 负责按合同执行并保留证据。人工或 Agent 审查时，先核对被测提交、触发方式、实际作业、
attempt 和原始制品。下面的判断服务于调查，不增加新的合入门槛。

1. **先看可比性。** 对照工作负载、资源配置、Runner 校准、样本覆盖及失败记录。
   同时看近期同条件运行和一份固定历史基线，分别识别突变和长期累积的退化。
   单轮波动可以提出疑点。证据不足时，用同机 A/B 或最小对照区分环境与实现。
2. **检查成功之外的余量。** 看未发出、拒绝、已受理却未闭合的数量和排空耗时。
   成功请求的 p99 无法体现失败者的等待。恢复检查即使刚好够线，也值得核对跨轮最小值、
   重连耗时和后续工作是否真的完成。[Loaded Recovery](../../integrations/worker-loaded-recovery/README.md#acceptance)
   分别核对连接和执行进展，空闲期的 HOT 样本不能替代这两项。
3. **审查验证本身。** 若增加机器资源、延长超时、缩短窗口、修改分母、替换调用路径或移除失败样本，
   先说明新旧合同各能证明什么。保留原始失败和不可比较的运行。缩减长期回归前，确认替代证据覆盖原有风险。
4. **按影响提出建议。** 报告中分开写观测事实、可能解释和下一步能排除哪种解释。
   一次性调查可以止于结论。只有需要长期保护的行为才值得持续验证。

两个历史例子说明这种审查能改变决策。2026-09-08 的
[同机对照](https://github.com/quiaingmuarua/xa_mass_platform/blob/b1c4ed215a8379b846c551cda53c6d9a40408f2c/integrations/worker-call-performance/baselines/2026-09-08-baseline.md)
中，减少 Redis 命令的候选实现因端到端退化被撤回。次日的
[RPC 归因](https://github.com/quiaingmuarua/xa_mass_platform/blob/b1c4ed215a8379b846c551cda53c6d9a40408f2c/integrations/worker-call-performance/baselines/2026-09-09-rpc-mainline-attribution.md)
显示 HTTP 响应数接近目标时，原响应中核验成功的结果仍有明显缺口。

### 公网 hourly 和 nightly 各验什么

[Public Runtime Acceptance](../../.github/workflows/independent-runtime-nightly.yml) 在 GCP 上有两个定时作业。读回执时先核对本次实际运行的作业和部署版本。

- 每小时第 15 分运行 [Staging Canary](../../distribution/server/README.md#hourly-staging-canary)。它检查常驻 Worker Group，经预置 raw RPC 通道和 Batch Checks 有限 Task 核对实际执行者与逐项结果，并核对 Batch Checks 的 CSV 和扣费。
- 每天北京时间 02:43 运行[混合验收](../../integrations/independent-runtime/consumer/README.md#public-runtime-acceptance)。runner 提供 Java Worker 和 Android App。唯一符合 restricted 条件的 App 离线时，普通 Task 和发票 RPC 应完成，原 restricted Items 应继续等待。App 以原 Worker ID 恢复后完成这些 Items，调用方核对结果、CSV 和扣费。

手动选择 `mode=nightly` 和 `target=local` 可用发布包跑同一混合验收。`mode=legacy` 手动运行纯 Java 示例。

[XA LLM Hourly](../../.github/workflows/xa-llm-hourly.yml) 是独立工作流，启用后计划每小时第 37 分触发。
按实际事件、UTC 时段和 `summary.json` 的 `runStatus`、`stage`、`evidenceStatus` 区分跳过、中断和完成。
对实际执行的批次，先用 `mode` 区分受控演练和真实调用，再从 `taskOutcome`、`flash` 和 `reference`
按任务 ID 关联明细。核对任务分布、判题版本、价格版本及用量覆盖后再比较成本。
缺失时段不能补作成功样本。详见[报告读法](../../xa-llm/acceptance/README.md#interpret-a-report)。

### 场景、性能与恢复 nightly

[XA LLM Streaming Performance](../../.github/workflows/xa-llm-streaming-performance.yml) 启用后计划在北京时间 05:23 运行。
从 `summary.md` 看 1,000/s 主档，按 `run-record.json` 的配置与环境核对可比性。
逐轮对照 `cases.jsonl` 的两种模型、拒绝和未完整响应，再从 `timeline.jsonl` 查看积压在哪一秒出现。
默认入口、扩大候选库存与主档分开。绿色作业可以包含饱和或无效窗口，直接校准成绩只属于发生器和受控上游。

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
