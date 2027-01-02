# XA LLM Web Workspace

`xa-llm/web` 是独立消费 `/api/v1/llm/*` 的前端工作台（与 `frontend/` 共享 Vite/Vitest 构建工具链和少量平台基础模块）。修改 XA LLM 页面通常**无需阅读后端 Java 源码**，直接以 OpenAPI 契约与下列自动化 Proof 为准。

## 1. 唯一契约与代码边界

- **API 真相源**：[openapi.json](../../frontend/public/reference/openapi.json)（完整声明全部 `/api/v1/llm/*` 路径与 DTO Schema）。
- [渠道与实例](../deployment/README.md#share-a-text-instance)共用管理 API 的协议映射。DeepSeek 和火山方舟预设、标准 JSON 均先核对型号与厂商，旧表单不得覆盖复合模板。首次采用校验 Host 返回的全部目标，之后按账号实际选择的协议展示凭据去向。Seedance 与文本可处在同一模板，账号按类型分离，关闭视频授权保留文本。个人 Key 每厂商选择一个渠道。模型广场按型号合并可用协议，选择 Key 后以实际渠道为准，Playground 可在该型号已获准的 Messages 和 Responses 之间选择。
- 模型库按型号匹配、官方请求名匹配、缺价和身份冲突筛选。厂商内的唯一官方请求名只用于[价格查找](../README.md#historical-usage-and-standard-value)，保持实际模型和渠道映射不变。
- **唯一 HTTP 边界**：业务域统一通过 [shared/api.ts](src/shared/api.ts) 的 `useWorkspaceApi()` / `apiTransportKey` 发起请求，禁止在业务组件内新增 `if (demo)` 双轨或直接引用 `preview/`。
- **架构护栏**：[architecture.test.ts](tests/architecture.test.ts) 强制校验领域依赖方向、无环、类型化 `InjectionKey`、`preview/` 隔离与主控台 `@/` 白名单；[openapi-contract.test.ts](tests/openapi-contract.test.ts) 校验路径、Zod Schema 与 [preview/transport.ts](src/preview/transport.ts) 对齐。
- **平台观测边界**：`scheduling/` 与 `shared/observations.ts` 消费 XA Mass 平台观测接口（`@/runtime-viewer/*`）；消费/管理类页面（`consumption/`、`supply/`、`members/`、`usage/`、`chat/`、`resources/`）通过统一传输读取 `/api/v1/llm/*`。申请、开户可用状态和确认共用平台 `/api/v1/projects/chat/enrollments/*`。演示环境使用同一组权限和接口，保留已撤权的成员关系供管理员移除。

### 消费组体验（仅前端 Mock）

[入口](src/main.ts)只为模拟工作台提供消费组能力。正式 API 仍使用现有单组、逐厂商分配和扩展流程。两种来源共用工作台、登录身份、协议判断、密钥交付、对话和明细。正式请求失败不会加载模拟数据。

- 管理员在[消费组](src/consumption/ConsumptionGroups.vue)按厂商固定渠道。全部型号限于选定厂商，视频要显式开放。复制只带配置。创建和授权给本人分两次确认。代理商仍只能为新客户选择一个获批的初始组。
- 成员可以加入多个组。[个人 Key](src/consumption/KeyPanel.vue)创建后永久绑定一个组，改用其他消费组需要选择或新建另一把 Key。每人最多 32 把未撤销的 Key，暂停和过期均占名额。重置只轮换密钥。
- 模型广场合并同一实际型号。详情按消费组核对报价、协议和请求去向，实际调用只用一把 Key 的组，不能跨组补齐能力。无实例仍可配置。切换 Key 或渠道时原会话与草稿保留在原处。
- [授权变更](src/preview/groups.ts)先核对影响，再按修订提交。改渠道只暂停该组对应厂商，本人确认后对本组的 Key 生效。移出成员后，即使重新加入，也要本人逐把恢复。删除要求没有成员且没有未撤销的绑定 Key。重建同名组使用新身份。
- [模拟计费](src/preview/meter.ts)按用户与消费组共享并发，按用户共享钱包。文本准入时固定渠道型号的四项基价、组倍率及 Key 信息。免费、仅统计、未完整交付和无法计量均不会扣模拟积分。历史明细使用当次记录，独立保留消费价值与实际扣款。视频按规格单独报价。仅在模拟环境明确提交视频任务后预留。签发 Key、查看报价、刷新及撤销 Key 都不创建任务。
- [模拟状态](src/preview/session.ts)按标签页隔离。切换账号或刷新保留已提交业务数据，旧版格式需要本人确认重置。明文密钥、聊天、草稿、待提交的操作令牌及在途请求不写入共享快照。显式模拟调用只产生本地记录。

[消费组用例](tests/consumption-groups.test.ts)覆盖授权、并发、扣款与恢复。浏览器走查见[前端指南](../../frontend/README.md#chat-conversations)。这些检查只覆盖交互与模拟规则。

### 从选模型到核对交付

正式 API 使用单用户组和逐厂商渠道分配。多消费组仅在 Mock 中提供。两者共用接入判断和页面。

- [接入资格](src/consumption/access.ts)按实际型号、厂商、协议、分组及指定渠道核对本人 Key。单一选择可预选，多把时由本人选择。最近使用只作提示。同一次接入保留明确选择，切换型号或 Key 时保留有效的原协议。不兼容或撤权时停止发送，等待本人重选。供给库存不决定消费授权。
- 从已接入的账号发起自用配置时，只推荐该账号实际采用的协议和型号。相同渠道的其他合格 Worker 也可执行，以当次回执核对实际供给。
- 从具体型号发起时，[Key 编辑器](src/consumption/KeyPanel.vue)只预选目标厂商。快捷扩展限于尚未分配该厂商且原有分配完整的有效 Key。保存前重读授权和修订，提交原分配和新增项，保存后核对有效分配。撤权、冲突或回执丢失时停止并提示核对，禁止重放。更换已有渠道须单独编辑。自用分组的创建和本人加入分别确认，取消入组会保留已创建的分组。
- [指南](src/resources/Guide.vue)对双协议型号默认展示 Claude Code，只有 Responses 时默认展示 Codex。配置只引用环境变量。接入目标和未提交的确认限于本次登录。用户主动[核对最近调用](src/resources/DeliveryCheck.vue)时查询本人近 15 分钟的 Key、型号、请求渠道及入口。实际渠道一致、协议结束、回执通过、终态成功写出且无写失败才确认交付。同一 Key 可能被多个客户端共用，任务结果需在客户端确认。
- 从 Claude Code 或 Codex 指南签发后，选择「继续配置客户端」可返回原配置。选择「带入 Playground 验证」才将明文交给当前登录内存，发送仍需本人操作。已有 Key 需要临时提供明文。原生协议验证不覆盖外部客户端的本地工具和配置。
- Playground 按响应中的 Message ID 精确核对本人 Key、型号、渠道和协议入口。已显示的回复、平台确认交付和实际扣款分别呈现。记录延迟、读取失败、身份不符和交付失败分开提示。手动核对只查缺失证据。中断可把问题放回空输入框，未完成问答不进入后续上下文。

### Playground

Playground 用于体验模型和初步核对一次消费。从「管理 Key」返回原会话时保留型号、协议和渠道，重新核对实际授权。独立从多型号 Key 进入时，先在模型广场选择型号。切换页面不会发起推理。

从模型广场选择型号和个人 Key，确认渠道、价格和协议。签发后可明确带入密钥，已有 Key 可临时粘贴。刷新后重新输入，暂停、撤销、重置或授权失效时清除对应凭据。登录与推理凭据独立。正式浏览器通过[公开消费入口](../README.md#browser-playground)核对实际目标，禁用跨域、重定向、登录 Cookie 和自动重试。

- **文本对话**只发起一次推理。**Agent 体验**可粘贴 JSON 对象数组或载入示例。输入原表限制为 256 KiB、1,000 行。[本地工具](src/chat/data-tools.ts)仅能读取本页数据结构，筛选、排序和分组统计。每次查询最多返回 20 行，每项工具输出最多 16 KiB。工具结果会发给所选上游。
- [执行器](src/chat/agent.ts)使用 AI SDK Core，接受模型、消息、工具集合、取消信号和事件回调。每个任务最多 6 次模型调用、12 次工具调用、同时 3 项工具、120 秒。最后一步关闭工具。SDK 解析事件并填回工具结果，执行器核对唯一成功终态、调用 ID 和参数后放行。异常或取消不自动继续。每步独立计费，按 Message ID 核对本人实际交付和扣款。延迟入账时仅复查一次，仍可手动核对。
- **清除数据**在本会话内移除原表、工具输入输出及原生协议上下文，保留可见问答、草稿和消费回执。可仅用完整问答继续。问答可能含有引用，删除本地内容请删除会话。已经交付给上游的内容无法撤回。生成中请先停止。
- 切换型号、协议、Key、目标渠道或更换已用的数据集会隔离上下文。[当前标签页快照](src/chat/history.ts)按账号和登录实例恢复问答、草稿、工具摘要及视频表单，最多 20 段会话、2 MiB。空间不足优先淘汰旧的非活动记录。明文个人 Key、原始数据、工具参数和结果、推理签名仅留内存。刷新不重放，恢复的 Agent 可仅用完整问答继续。退出清空，浏览器禁用存储时降级为内存模式。
- **视频生成**仅随 Mock 构建。确认报价后按提交标识创建一笔任务。前 2 秒排队，可取消。生成中保持预留，约 6 秒完成，成功仅结算一次，取消和失败释放预留。历史和钱包共用[任务事实](src/preview/videos.ts)。从分组进入保留该组的消费范围，任务详情按本人任务 ID 打开。可从记录返回，预览和下载的是固定静音样片。

任务结果、实际工具执行、每步平台交付和钱包扣款分别核对。只收到文本的 Agent 回答不证明工具可用。「复制诊断信息」按[字段白名单](src/chat/report.ts)提取调用标识、阶段、耗时与结果，不复制输入输出、原始错误、会话或凭据。

方舟 Responses 的进行中函数项可能在开始时省略 `arguments`。工作台给锁定的 OpenAI Provider 开始事件校验补空串默认值，执行详情标记本次兼容。完成项和工具参数仍须通过校验。升级 SDK 时先用 [Agent 回归](tests/browser-agent.test.ts)核对两种起始形态，原生支持后移除 pnpm 补丁。此兼容只覆盖浏览器，不推断其他客户端行为。

### 消费报价和历史

Playground 标明 SDK 总输入，调用记录中的普通输入另列。按用量明细[计算总输入](src/shared/tokens.ts)时，普通输入、缓存读取和缓存写入必须齐全。缺失项保持未知。缺少标准价、仅统计和免费分别展示。

在正式环境的模型页未选 Key 时，可按授权渠道比较价格。选定 Key 后，模型页、Key 编辑器和 Playground 使用本人 `GET /consumption` 的报价。官方原价保留币种，适用价格以积分 / 1M Tokens 展示。管理员在用户组中设置倍率，预览使用同一份官方参考字典。页面加载或主动刷新时读取报价，最终以请求准入时的快照为准。

**使用情况 → 存储与消费结算** 区分全局结算容量、局部计量暂停和统计新鲜度。项目管理员从最近异常进入调用追踪时，仅在当前登录内传递实际模型、请求渠道和流式条件。按近 15 分钟核对实例和回执，刷新或分享链接不自动取得全局范围。已恢复准入仍需核对根因。

[个人 Key 管理](src/consumption/KeyPanel.vue)支持暂停、恢复、重置密钥和消费保护。本人平台登录与个人调用密钥分开。重置仅展示一次新密钥。列表使用服务端当日、累计扣款和并发，金额以十进制字符串传输。查看明细仅带稳定 Key ID，默认查本人今天的调用。演示不进行真实扣款。详见[个人 Key 合同](../README.md#personal-api-keys)。

[业务对账](../README.md#business-reconciliation)从使用情况进入。管理者首次打开时才加载报表组件。可以查询三个视角，按完成日期下钻至原始调用。浏览器只把查询范围带入获准的钱包入口，切换应用沿用对话退出确认。两端共用无业务依赖的[报告日历格式化](../../frontend/src/report-calendar.ts)，分别使用服务端返回的时区及固定偏移量。

[美元定点计算](src/shared/pricing.ts)负责四种单价和逐项金额的精确展示。使用情况默认展示实际消费与官方标准价值，明细和追踪使用当次调用的历史快照。全局按建组身份下钻，改名保持连续，同 ID 重建分开统计。旧记录显示历史未启用，和免费、未计价区分。口径见[历史调用](../README.md#historical-usage-and-standard-value)。

从 Playground 打开「查看本次调用」时，历史写入可能还在提交。首次按 Message ID 查询本人明细为空时，页面短暂等待后用新快照再查一次。切换页面、身份或筛选后停止，仍查不到则提示手动刷新。只读历史，不重新发送模型请求。

### 页面组织

[工作台导航](src/navigation.ts)按当前权限生成入口及选中状态。[站内任务衔接](src/shared/useWorkspaceJourney.ts)只传递本次登录中的模型、渠道、分组和目标页面。供给编辑器通过插槽交出已经启用的账号范围，[消费模块](src/consumption/ServiceAccess.vue)处理本人授权、团队授权和签发操作。新增入口复用这些判断。正式页面和演示共用组件，凭据只留在提交表单或一次性交付视图。

[服务列表](src/resources/serviceInventory.ts)按全局渠道归集配置和核准的样本，同名本地渠道不能据此合并。新登记 Worker 缺少实例身份时，保留登记提示，连接完成后可手动重新核对账号。缺失的并发保持未知。已安装、网络连接、调度状态、在途执行和实际交付分别核对。保留中可能来自执行租约或重连恢复。列表按需展开，每次显示 20 个账号。管理员主动从账号进入“查看全局调用”时，当前登录实例会把 Host 和账号传给下一次历史查询，刷新或分享链接不会继承全局范围。目录登记、实例启用、本人授权、真实交付分别核对。使用[首次接入流程](../../frontend/README.md#xa-llm-workspace)体验空受管 Host、新消费者和多渠道账号。

## 2. 本地验证（Windows / Linux 通用）

在 `frontend/` 目录下执行：

```sh
corepack pnpm run typecheck
corepack pnpm run lint
corepack pnpm exec vitest run ../xa-llm/web/tests/ tests/chat-console.test.ts
corepack pnpm run build:lab
```

无后端静态预览：`corepack pnpm run dev:llm`。

## 3. 真实 Runtime 交互实验（Linux / Ubuntu）

需要现成的 Runtime ZIP 及 Linux 网络命名空间依赖（见 [Operator Journey](../acceptance/README.md#operator-journey)）。前端改动后执行 `corepack pnpm run build:lab`（跳过文档站构建，约 20 秒产出 `frontend/dist/`），刷新浏览器即可生效，无需重启 Runtime：

```sh
sudo unshare -n -- env PATH="$PATH" JAVA_HOME="$JAVA_HOME" \
  python3 -B -u xa-llm/acceptance/run_operator_lab.py \
  --runtime-zip /path/to/xa-mass-server-runtime.zip \
  --frontend-dist frontend/dist \
  --state-dir /tmp/xa-llm-lab \
  --until authorization
```

- 启动后查看 `/tmp/xa-llm-lab/manifest.json` 获取 `loginUrl`、`simulatorUrl`、`caFile`、`pid`、`staleRuntimeWarning` 及 `0600` 凭据文件路径（`admin.key`、`alice.key`、`alice-personal.key` 等）。
- 可选阶段：`--until empty|supply|authorization|playground|operator`。
- 同命名空间内的自动化浏览器可直接访问 `loginUrl`；若从宿主机/Windows 浏览器访问，可通过 `sudo nsenter -t <pid> -n` 转发 Nginx 端口（不破坏隔离边界）。
- 结束并清理进程与 Redis：`touch /tmp/xa-llm-lab/finish` 或 `Ctrl-C`。
