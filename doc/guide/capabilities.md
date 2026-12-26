# 能力与实测范围

Status: current capability guide with explicitly dated evidence.

[当前功能](index.md)与下列固定条件的观测分开阅读。这里提供可追溯的摘要，
不表示当前 checkout、当前主机或未来运行已经通过。精确 workload 和判据由对应 Owner 维护。

<a id="external-public-closeout"></a>
## 外部公网验收收尾

4.12.0 的 Project 绑定切换、控制面 SQLite v2 升级及互补目标 Canary，见[该版本的发布验收记录](https://github.com/quiaingmuarua/xa_mass_platform/blob/f03be58ebcde4a312e2e483ad6e8df0e8ba8ad18/distribution/server/RELEASE-4.12.md#accepted-deployment-and-closeout-2026-12-07)。

| Workload／用途 | 日期与被测版本 | 已完成结果 | 边界与原始证据 |
| --- | --- | --- | --- |
| Chat 公网派发到独立 GCP Worker Host | 2026-12-11，staging Runtime 4.18.0、Host 4.19.0 | 三个副本的连接和模型属性均已核对。两个固定模型各一轮命中新机，均收到经序号、字节数和 SHA-256 核验的 `complete` 回执，对应 Provider 计数增长后回到空闲 | [当次脱敏记录](../../xa-llm/acceptance/observations/2026-12-11-staging.json)。第二个 0.6B 副本当时在线，两轮请求均未派给它。本次公网样本未演练停机、Stop 或重启，也不用于估算持续性能。 |
| Runtime 4.7.0 保留 Scope 升级与控制面 SQLite 迁移验收 | 2026-11-26；Runtime 4.7.0 `adcb7761dd4968395054ce28a87e082ff54eefc2`（`configurationId` `sha256:3d50c770…`），启用 `/var/lib/xa-mass/control-plane.sqlite`（schema 1，WAL）并复用原 scope／历史库／Nginx 规则，常驻 Host 4.4.2 与 kit 4.4.4 不变 | 首次启动自动从 `users.json` 导入 2 角色／7 用户／5 条 Project 授权到 `control-plane.sqlite` 且未生成 `users.json.lock`；双 SQLite `quick_check=ok`；本机 `/actuator/prometheus` 输出 94 行 `xa_mass_*` 且公网 404；`/runtime/workers`、`/storage/tasks`、`/runtime/tasks`、`/docs/` 均 200 且 `/docs/` 提供 `adcb7761d`；公网认证 `/me`、`/users`（7 人）、`/worker-groups`（10 组、`unreadable=0`、全部 `editable=true` 与 `deletableByConfig=true`）及动态组 `accept-470-smoke` register→update→delete 通过；`persistent-workers` 观测 10/20 `activeHot` + 10/20 `recovery`（未触碰 Ali Host），三 Item 有限 MD5 任务（含导出）与三 Item RPC MD5 独立校验通过；旧 4.6.0 二进制与恢复点已清理 | 升级、控制面 SQLite 首次导入与公网接口/执行闭环验收，未包含本轮 10k 负载观测。制品指纹与细节见 [4.7 发布契约](../../distribution/server/RELEASE-4.7.md#accepted-deployment-and-closeout-2026-11-26) |
| Runtime 4.6.0 保留 Scope 升级验收 | 2026-11-26；Runtime 4.6.0 `d4ff703aed33b4906da36002ac3d79b1bb6c4e0e`（`configurationId` `sha256:821d6284…`），复用原 scope／SQLite／`users.json`，常驻 Host 4.4.2 与 kit 4.4.4 不变 | 本机 `/actuator/prometheus` 输出 175 行 `xa_mass_*` 指标且公网 404；`/runtime/workers`、`/storage/tasks`、`/runtime/tasks` 均 200，`/task-workbench` 404，`/docs/` 提供 `d4ff703ae`；公网认证 `GET /api/v1/worker-groups`（10 组、`unreadable=0`）、bindings `projects` 拓扑及临时动态组 register→update→startup_seeded 400→delete 闭环通过；`persistent-workers` 观测 10/20 `activeHot` + 10/20 `recovery`（未触碰 Ali Host），三 Item 有限任务（含导出）与三 Item RPC 独立 MD5 核对通过；SQLite `quick_check=ok`，服务端 0 WARN；旧 4.5.0 二进制与临时恢复点已清理 | 升级与公网接口/执行闭环验收，未包含本轮 10k 负载观测，交互式浏览器核对及剩余 10 个常驻节点状态待按需在 Ali Host 侧核对。制品指纹与细节见 [4.6 发布契约](../../distribution/server/RELEASE-4.6.md#accepted-deployment-and-closeout-2026-11-26) |
| Runtime 4.5.0 保留 Scope 升级与 10k 实测 | 2026-11-25；Runtime 4.5.0 `a0db0cf30e466d305d37e9a880525d80b2316a44`（`configurationId` `sha256:e4b29267…`），复用原 scope／SQLite，常驻 Host 4.4.2 与 kit 4.4.4 不变 | 本机 `/actuator/prometheus` 输出 94 行 `xa_mass_*` 指标且公网 404；`/runtime/tasks` 200、`/task-workbench` 404；20 常驻 Worker 自动重连；三 Item 有限任务（含导出）与三 Item RPC 独立 MD5 核对通过；SQLite `quick_check=ok`；认证浏览器只读交互检查 0 控制台报错；公网 10k 观测（[Run 45558600390](https://github.com/quiaingmuarua/xa_mass_platform/actions/runs/45558600390)）7 `passed`／2 `saturated`，cleanup confirmed，Pacer 派发/结果 254,945 精确守恒，服务端 0 WARN；旧 4.4.5 二进制与恢复点已清理 | 升级验收与单轮开环 10k 观测，不代表持续 2,000 TPS 容量或长期 SLA。制品指纹与细节见 [4.5 发布契约](../../distribution/server/RELEASE-4.5.md#accepted-deployment-and-closeout-2026-11-25) |
| 公网 Performance 七日观测的前四日 | 2026-11-20–23；kit 4.4.4 `01f795013ee9ded817304eba26e40805a21ddb89`，Runtime 4.4.5 `520b7ce314de24ad42ea079f97491919a24852b4` | 每日两个 Group 各 5,000 Worker；Any／targeted／Direct × 500／1,000／2,000 到达/s，一次重复、每 case 30 秒；四轮共 36 项 `passed`，1,260,000 正式响应与成功 Result 闭合；429／未知提交／客户端超时为 0，四轮自动 cleanup confirmed | 该记录只覆盖前四日，不能推出饱和吞吐、最大 TPS 或长期 SLA。停止波存在 KERNEL best-effort 证据丢弃，不能由 case 通过推定调度证据完整。[四轮观测与原 Run](../../integrations/worker-call-performance/observations/external/2026-11-23.json) |
| 公网 10k 停止波证据预算复验 | 2026-11-23；同一 kit 4.4.4／Runtime 4.4.5，Report 每队列预算 1,000 → 20,000 | 原 workload 得到 8 项 `passed`、1 项 `saturated`；`task-any-2000` 因在途上限缩为 10 秒测量窗；实际计划 275,000、发送 273,141、not-sent 1,859，全部已发送 Result 在 drain 后成功；429／无 HTTP 响应／未知提交／客户端超时为 0；自动 cleanup confirmed | 未缩短时的名义计划为 315,000；提前结束后的 40,000 次没有尝试。完整核对本轮 10,000 身份均为 network `unknown`／调度 `RECOVERY`，原 20 常驻连接仍在；所核对日志未见新增同类 Report WARN。不证明持续 2,000 TPS、每瞬间状态或 Android 问题已修复。[Run 45116963479](https://github.com/quiaingmuarua/xa_mass_platform/actions/runs/45116963479)、[证据及维护失败记录](../../integrations/worker-call-performance/observations/external/2026-11-23.json) |
| 持久 Java Host 的空闲与断网恢复 | 2026-11-18；Host 4.4.2 `ccf676801663f953169f2d03058cbe7236a01123`，Runtime 4.4.0 | 原 20 个身份，75 分钟有界空闲观察；一次约 120 秒出站 DROP 后，GCP 在恢复后 59.619 秒确认 20 connected；进程与输入保留 | 有采样间隔和 TCP 换连；不证明零瞬断、所有故障或 Android 恢复。[原始观测](../../integrations/worker-call-performance/observations/external/2026-11-18.json) |
| 旧公网 Loaded Recovery 基础档 | 2026-11-12 运行，11-13 收尾；Runtime／kit 4.2.0 `aaed8d648c19e2f6332f37b4e831b0b194d5553b` | 1,000 → 999 Worker，两阶段各 10 Task × 5,000 Items，100,000 结果及完整导出，`diagnostic-passed` | 原公网 15k → 10k 目标及直接公网 10k 对照未通过建连；调查按 1,000 档结束。与上面的 Performance 是不同 workload。[收尾结果](https://github.com/quiaingmuarua/xa_mass_platform/blob/69773ada6b5bd6c67d3d5ee2b2adf6c5269c5db2/external-release-load/20261113-v4.2.0-closeout/closeout.json) |
| Runtime 升级与 RPC 回收现场验收 | 2026-11-19；Runtime 4.4.5 `520b7ce314de24ad42ea079f97491919a24852b4`；复用原 scope／SQLite，RPC 回收显式启用 1h／24h | 三 Item 有限任务与三次新 RPC 的 MD5 核对通过；首轮维护删除 892,741 inputs、250,774 Scores、69 Results；原 20 Worker 经显式 Lab start 恢复，清理已确认 | 这是运维验收；不证明自动重连、容量或未来数据量下的回收时延。制品／配置指纹、计数口径及限制见[固定升级记录](https://github.com/quiaingmuarua/xa_mass_platform/blob/9c30061d0188036f48b296c1be2cdd3872416b45/distribution/server/RELEASE-4.4.md#bounded-onsite-acceptance-and-closeout) |

前四日的 15,709 个、预算复验的 6,841 个 HTTP 已接收但初读未见 Result 的请求，
均在原身份下 drain 成功；它们不是未知提交。cleanup 的 Worker `unknown` 是连接投影，
不等于请求结果 unknown。Runner 成功也不把原有 `saturated` 改写为 `passed`。
预算复验的维护中发生五次配置读取权限失败，修正后显式重置启动限制；常驻 20 Worker
经原 Lab 手工恢复且 Host 进程不变，这不属于自动重连证明。较早停启的原因仍未知。
维护开始至恢复就绪确认约 4 分 20 秒，不是逐瞬间测得的停机时长；验收后本次恢复点已删除，
两台主机操作记录均已关闭，旧 scope 与 SQLite 数据保留。
资源样本的来源和覆盖范围保留在原始记录中：四轮未采集 Server／Redis／JFR 的负载期数据，
复验另有一次现场资源读取；不能把 Nginx 多进程 RSS 相加值当成独占内存。

早期 4.4.0–4.4.3 的 `invalid`、`saturated`、未知提交和清理不确定性继续保留在两份
[11-18](../../integrations/worker-call-performance/observations/external/2026-11-18.json)／
[11-19](../../integrations/worker-call-performance/observations/external/2026-11-19.json)观测中。
后续成功不改写原始状态，也不授权重放。公网 Loaded 的网络定位与未证实归因留在
[固定收尾报告](https://github.com/quiaingmuarua/xa_mass_platform/blob/69773ada6b5bd6c67d3d5ee2b2adf6c5269c5db2/external-release-load/20261113-v4.2.0-closeout/closeout.md)
及其[证据索引](https://github.com/quiaingmuarua/xa_mass_platform/blob/69773ada6b5bd6c67d3d5ee2b2adf6c5269c5db2/external-release-load/20261113-v4.2.0-closeout/evidence-index.json)，已结束调查不作为待办。

当前公网性能测量由 `main` 上手动选择 `external` 触发，复用曾用于
[限期七日观测](../../integrations/worker-call-performance/README.md#seven-date-external-observation)
的 Performance consumer。该定时窗口已结束。旧 Loaded 公网 Actions 路线已退役，
本地 Loaded Nightly 与包内交付检查仍保留。操作入口见[运维指南](operations/deploy.md#外网观测入口)。

## XA LLM 的执行与评估

2026-12-25 的 [5.0 首次 PG 切换](../../xa-llm/acceptance/observations/2026-12-25-v5.0.0-pg-staging/summary.json)保留了 16 个账号、原个人 Key、206 个外置和 203 个内置执行身份。普通成员以同一把临时个人 Key 完成两次独立的自托管 Qwen 调用。撤销后重启 Runtime，复核原有两条未计价明细和回执。此次没有验证商业渠道推理或即时追问。商业 Hourly 在切换期间暂停，于 2026-12-26 [独立验收后恢复](../../xa-llm/acceptance/README.md#operating-hourly)。

[同期公网验收](https://github.com/quiaingmuarua/xa_mass_platform/actions/runs/51697772358)核对了 300 条定向 RPC 结果和 1,000 条 Batch Checks 结果。两个常驻组的 1,200 个原身份均经 Lab 显式恢复，未重建清单。

2026-12-23 的 [4.29 公网验收](../../xa-llm/acceptance/observations/2026-12-23-v4.29.0-staging/summary.json)
核对了 13 个平台用户、两台 4.24 Basic Host 的 206 个外置 Worker 和 200 个内置 Worker。
个人消费模式与远程管理保持关闭。Hourly 继续核对 403 个获准身份。
自托管 Qwen 的 6 次请求中有 5 次取得完整回执，另一次 1.7B 即时追问在绑定前超时。
随后观察的 256 个就绪候选全部属于 DeepSeek。另开会话间隔 65 秒后追问成功并复用了原 Provider。
该结果不能证明即时追问稳定。详见[执行记录与限制](../../xa-llm/acceptance/README.md#public-deployment-evidence)。

2026-12-19 的 [4.28 公网验收](../../xa-llm/acceptance/observations/2026-12-19-v4.28.0-staging/summary.json)
核对了新版工作台、网关和 206 个外置 Worker。两款自托管 Qwen 共完成 4 次调用，
包括 300 KiB JSON、同会话追问和 Playground 到 Usage 的调用追溯。
4.28 切换时沿用平台认证和外置 Basic 接入，个人消费模式留待单独迁移。当时 Hourly 检查原有 203 个身份。

2026-12-19 的 [4.27 公网验收](../../xa-llm/acceptance/README.md#public-deployment-evidence)
核对了新版工作台、两台 4.24 Host 的 206 个 Worker 和两款自托管 Qwen 的 4 次调用。
其中一笔 JSON 用空白填充到 300 KiB，超过旧版默认字节上限。工作台通过 Message ID
定位了 Playground 调用及执行回执。4.27 切换时保留原有成员开通和模型授权，未启用受管供给。
Hourly 沿用原先获准的 203 个 Worker，覆盖范围小于本次部署核对范围。

2026-12-17 的 [4.26 公网验收](../../xa-llm/acceptance/README.md#public-deployment-evidence)
覆盖独立工作台、个人用量和 Server Streaming。两台 4.24 Host 保持运行，206 个通道身份一致。
双 Qwen 的 4 次官方 SDK 调用和 1 次 Playground 调用均关联到本人用量和执行回执，
其中一次追问复用了原 Provider。成员开通保持关闭，未新增付费模型验收。
接管时按[现场记录](operations/deploy.md#release-preview)核对实际安装和操作状态。

2026-12-17 的 [4.25 公网记录](https://github.com/quiaingmuarua/xa_mass_platform/blob/6d33dd7c48a0a78e385225a30de88f640196276e/xa-llm/acceptance/observations/2026-12-17-v4.25.0-staging/summary.json)
覆盖 Runtime 4.25 与两台 4.24 Host。核对两端身份得到 206 个已连接通道，其中 200 个提供 DeepSeek。
该次 Console 采样只显示 3 个 Provider 并提示截断。应用的 64 个在途请求额度由所有模型共享，未测付费上游并发上限。

该部署把 `claude-sonnet-5` 映射到 **DeepSeek Flash**。Windows Desktop 直连 HTTPS，
含自动检查共 8 次提交、8 份核验回执，追问复用一次 Provider。Code 返回的公式通过 5 条断言，
本轮未执行工具或编辑文件。[验收范围与历史问题](../../xa-llm/acceptance/README.md#public-deployment-evidence)
按版本保留。后续合入 main 的[独立工作台](../../xa-llm/README.md#console-workspace)不在该发布包内。

下表列出此前的业务结果。4.23 公网部署使用独立 Host 4.22.0，各项验证的提交和执行环境见原记录。
按[部署单元](operations/deploy.md#接管-xa-llm)核对现场，按[验证问题](verification.md#先分清要回答的问题)选择证据。

| 环境与日期 | 实际观测 | 结论边界 |
| --- | --- | --- |
| [公网验收，2026-12-14](https://github.com/quiaingmuarua/xa_mass_platform/blob/394a5e4e3b3b08d0033688dd5e008ae81d4dac98/xa-llm/acceptance/observations/2026-12-14-v4.23.0-staging/summary.json) | 两台 Host、六个 Provider、八个 Worker。DeepSeek 六次提交用到两个副本，Claude Code 经 Go 三次提交后修改了指定文件，独立测试通过 | 这轮未调用 Magpie。其他版本待验收的上游和浏览器结果不变 |
| [隔离工具任务，2026-12-14](https://github.com/quiaingmuarua/xa_mass_platform/blob/0200f45eab0343e297fe7646f702d98bf228d18b/xa-llm/acceptance/observations/2026-12-14-evaluation/summary.json) | 基于 `394a5e4e3` 的实验工作树，36 次执行闭合，18 项任务通过 15 项。同副本与跨副本的第二轮均有 640 / 3,370 个输入 Token 命中缓存 | 每组仅六项任务且共用上游账号，不能据此确定缓存边界或亲和性收益 |
| [Hourly 启用记录，2026-12-15](https://github.com/quiaingmuarua/xa_mass_platform/blob/524eb2c09586be55a4a774c47e4f19c02149a596/xa-llm/acceptance/observations/2026-12-15-hourly/activation.json) | 调用方 `0200f45ea`，手动和首次定时批次各完成十条流，每轮四项 Flash 任务通过三项。操作方另查了二十条 Runtime 回执 | 当次未通过的表达式被沙箱规则拒绝。常规定时作业只用受限消费身份，不能独立查主机日志 |

### 本地流式容量基线

[2026-12-15 的实验报告](https://github.com/quiaingmuarua/xa_mass_platform/blob/b1c4ed215a8379b846c551cda53c6d9a40408f2c/xa-llm/acceptance/observations/2026-12-15-streaming-capacity/findings.md)
使用 Linux / WSL2、16 个逻辑 CPU 和受控模型上游。两段实验代码分别为 `6901ef100` 和
`664503050`，保留 123 个窗口。停读夹具首次排空超时，修正后整组重测，详见
[制品与校准](https://github.com/quiaingmuarua/xa_mass_platform/blob/b1c4ed215a8379b846c551cda53c6d9a40408f2c/xa-llm/acceptance/observations/2026-12-15-streaming-capacity/environment.json)。

- 隔离网关提高限流后，闭环并发与副本数相同。8 到 64 个副本下，250 ms 短流的窗口完成吞吐中位数由 17.47 增至 147.52 次/秒，2 秒流由 3.60 增至 28.80 次/秒。没有测出最大容量。
- 固定正文 8 KiB，增量从每秒 5 次升至 80 次，Runtime 与 Host 合计 CPU 用时从每次成功执行 29.37 ms 增至 92.34 ms。不能单独归因于同步锁或 HTTP Flush。
- 在 12 个 A/B 和 4 个 B/C 副本上，8 条 B 长请求与短请求竞争时，C 有 36/720 次超时。其中 33 次与 B 占满右侧四个上游槽位重叠超过 4.8 秒。上游占用无法证明另一侧 Worker 当时可被 Kernel 领取。

这项[本地手动实验](../../xa-llm/acceptance/capacity/README.md)的开环压力点按当轮闭环吞吐计算。
下面 Java Worker 的固定到达率成绩只适用于对应调用路径。

### 固定短流挑战

[2026-12-15 的三轮本地结果](https://github.com/quiaingmuarua/xa_mass_platform/blob/0f34d31541d452800d8dd5033abad136f47cd38d/xa-llm/acceptance/observations/2026-12-15-streaming-performance/findings.md)
使用测量代码 `cb096ff20`，复用上述 WSL2 机器和发布组合。两个 Host 各供给 32 个副本，
受控上游在 8 ms 内计划发送两个正文增量并结束。每档预热 15 秒，测量 30 秒。

| 每秒计划到达 | 窗口核验完成数/秒的中位数 | 三轮到达批次成功数（含排空） | 判定 |
| ---: | ---: | ---: | --- |
| 100 | 100.23 | 9,000 / 9,000 | 三轮达标 |
| 250 | 249.83 | 22,500 / 22,500 | 三轮达标 |
| 500 | 313.33 | 28,160 / 45,000 | 三轮饱和 |
| 1,000 | 294.00 | 26,591 / 90,000 | 三轮饱和 |

主档入口允许每秒 2,000 次请求。1,000/s 时实际发出全部计划请求，Runtime 返回 63,309 次
429，另有 100 次 502 或 504 未观察到 Worker 绑定。单独把候选库存目标从 32 调到 64 后，
该档中位数为 344.33/s，三轮仍然饱和。详见[逐窗数据](https://github.com/quiaingmuarua/xa_mass_platform/blob/0f34d31541d452800d8dd5033abad136f47cd38d/xa-llm/acceptance/observations/2026-12-15-streaming-performance/cases.jsonl)。
这轮没有测量 250 和 500 之间的速率。对照可用于选择调查方向，尚不足以决定生产参数。
独立[源码 Nightly](../../xa-llm/acceptance/capacity/README.md#mixed-delivery-nightly)另按提交、环境和校准比较。

### 单个 RPC Task 的规模探索

[2026-12-15 的 WSL2 实测](https://github.com/quiaingmuarua/xa_mass_platform/blob/18bac10470cc86c46088eba7dc82880eb4a2e481/xa-llm/acceptance/observations/2026-12-15-streaming-scale/findings.md)
在本地隔离环境扫描了 17 组配置。固定 64 个 Worker 时，单独增加会话额度没有持续提高吞吐。
使用 256 个 Worker、512 个会话、256 份候选和 1,000 的派发批量上限时，
一次 1,000/s 扫描窗口内完成 1,003.4/s，当批 30,000 条全部成功。
独立复测中，三轮都达标的最高档是 500/s。2,000/s 下主要损失来自应用拒绝。

同一次成功启动的环境内，1,024 个 WSS Worker 均取得资格且都完成过请求。
最大规模默认批量对照的三轮确认中，两轮未能在时限内启动，整套实验记录为未完成。
[复现入口](../../xa-llm/acceptance/capacity/README.md#scale-exploration)仅供手动研究，生产默认仍为 64 个会话。

## 源码 Nightly 的固定性能快照

以下不是最新 main 成绩，而是北京时间 **2026-10-20 03:39** 的
[Run 39310825184](https://github.com/quiaingmuarua/xa_mass_platform/actions/runs/39310825184)，
被测 commit `2699da1e321b38d5d622f91ac07d2d9c11505834`，`laneConfigVersion=3`。
原始聚合见固定 [run-record](https://github.com/quiaingmuarua/xa_mass_platform/blob/e69d5f57e597a3e7ac2268a31b897386a0b32dcc/runs/20261019T193906Z-39310825184-1.json)。

环境为 4 个逻辑 CPU、Java 21、Redis 7.4.10、`DEFAULT` Pacer preset，带 lane 专用覆盖：
assignment-batch-limit 为 1,000、report-queue-capacity 为 10,000、max-probe-items-per-round 为 1,000，
各 Group Any 补给目标 1,000。完整条件见[被测版本 Owner](https://github.com/quiaingmuarua/xa_mass_platform/blob/2699da1e321b38d5d622f91ac07d2d9c11505834/integrations/worker-call-performance/README.md)
与[配置生成](https://github.com/quiaingmuarua/xa_mass_platform/blob/2699da1e321b38d5d622f91ac07d2d9c11505834/integrations/worker-call-performance/run_worker_call_performance.py)。
这些覆盖值不能作为默认部署能力。

| Workload | 固定条件 | 三轮结果（全部 `passed`） |
| --- | --- | --- |
| 深 backlog，Any Pool | 两 Group 各 4,000 Worker；每 Group 预置 600,000 Items；热身 15 秒、测量 30 秒 | 完成中位数 9,773.27 Items/s，min 9,650.03、max 10,040.00 |
| 深 backlog，指定 Worker | 同上；测量期间无新增 HTTP 输入 | 完成中位数 10,155.37 Items/s，min 10,000.00、max 10,560.00 |
| Open-loop，Task Any | 2,000 Worker；两个 Group 合计每秒 2,000 次到达 | 各轮指标中位数：p50 136.43ms、p99 245.46ms，HTTP 成功比例 1.0 |
| Open-loop，Task 指定 Worker | 同上 | p50 132.29ms、p99 240.84ms，HTTP 成功比例 1.0 |
| Open-loop，Direct Call | 同上，投递对照路径 | p50 4.74ms、p99 28.33ms，HTTP 成功比例 1.0 |

深 backlog 的完成时间来自成功 `RESULT_STORED` Owner 调用返回事件，并与完整生命周期和唯一有效导出核对；
它不是 Redis 精确提交时间或客户端收到答案的时刻。Open-loop 的 `completedPerSecond` 包含窗口结束后的 drain，
不能理解为全部结果在到达窗口内完成。表中 percentile 是各轮指标的中位数，未合并原始请求重算；
成功比例也不是严格的一秒 deadline 达成率。Direct Call 不创建 Item，不能用其延迟替代任务延迟。

## 恢复与稳定性证明的固定规模

[本地 Loaded Recovery](../../integrations/worker-loaded-recovery/README.md)使用 15,000 prepared／10,000 retained Worker，
连接门槛 14,800／9,900；四个阶段各 50,000 Items，共 200,000 Items，含一次 TERM、两次 KILL 的 Server 恢复。
这是当前 proof 的配置与验收范围，不是一次新运行结果或测得的最大承载量。
执行进展、完整导出与资源采样共同支持该 lane 的结论；不能推广为所有 Worker 同时 HOT、任意故障或无限持续运行。

## 如何比较与更新

下表采用 [Worker Call Performance 的开环判据](../../integrations/worker-call-performance/README.md#case-status-and-validity)。
XA LLM 容量报告和业务评估有各自的状态定义，不能直接套用。

| 状态 | 阅读方式 |
| --- | --- |
| `passed` | 条件满足后再读指标、重复次数与 spread |
| `saturated` | 到达触及 in-flight 上限；admitted rate 不是 Server 最大完成吞吐 |
| `invalid` | 测量前提不成立，不参与性能比较 |
| `failed` | 正确性底线或 fast-fail 触发，查看原始失败证据 |

更新摘要时同时更新日期、commit、环境／配置、统计口径、状态和不可变证据，
不只替换最大数字。不同 workload、Worker 数、measurement 版本和配置不能混成一个平台 TPS。
保留仍有价值的代表性结果，替换已失效的叙述，过程留在既有观测与 Git；不新增逐轮维护日记。

这些结果不证明 Android 真机、外部业务服务、真实短信有相同性能，也不证明大量活跃 Task、
任意 Group 分布、多租户隔离或严格公平。选证明从[验证入口](verification.md)开始；
部署版本与实时状态从[运维入口](operations/deploy.md#release-preview)核对。
