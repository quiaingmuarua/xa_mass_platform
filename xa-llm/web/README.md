# XA LLM Web Workspace

`xa-llm/web` 是独立消费 `/api/v1/llm/*` 的前端工作台（与 `frontend/` 共享 Vite/Vitest 构建工具链和少量平台基础模块）。修改 XA LLM 页面通常**无需阅读后端 Java 源码**，直接以 OpenAPI 契约与下列自动化 Proof 为准。

## 1. 唯一契约与代码边界

- **API 真相源**：[openapi.json](../../frontend/public/reference/openapi.json)（完整声明全部 `/api/v1/llm/*` 路径与 DTO Schema）。
- [渠道与实例](../deployment/README.md#share-a-text-instance)共用管理 API 的协议映射。DeepSeek 和火山方舟预设、标准 JSON 均先核对型号与厂商，旧表单不得覆盖复合模板。首次采用校验 Host 返回的全部目标，之后按账号实际选择的协议展示凭据去向。Seedance 与文本可处在同一模板，账号按类型分离，关闭视频授权保留文本。个人 Key 每厂商选择一个渠道。模型广场按型号合并可用协议，选择 Key 后以实际渠道为准，Playground 只接受该型号的 Messages 路径。
- 模型库按型号匹配、官方请求名匹配、缺价和身份冲突筛选。厂商内的唯一官方请求名只用于[价格查找](../README.md#historical-usage-and-standard-value)，保持实际模型和渠道映射不变。
- **唯一 HTTP 边界**：业务域统一通过 [shared/api.ts](src/shared/api.ts) 的 `useWorkspaceApi()` / `apiTransportKey` 发起请求，禁止在业务组件内新增 `if (demo)` 双轨或直接引用 `preview/`。
- **架构护栏**：[architecture.test.ts](tests/architecture.test.ts) 强制校验领域依赖方向、无环、类型化 `InjectionKey`、`preview/` 隔离与主控台 `@/` 白名单；[openapi-contract.test.ts](tests/openapi-contract.test.ts) 校验路径、Zod Schema 与 [preview/transport.ts](src/preview/transport.ts) 对齐。
- **平台观测边界**：`scheduling/` 与 `shared/observations.ts` 消费 XA Mass 平台观测接口（`@/runtime-viewer/*`）；消费/管理类页面（`consumption/`、`supply/`、`members/`、`usage/`、`chat/`、`resources/`）通过统一传输读取 `/api/v1/llm/*`。申请、开户可用状态和确认共用平台 `/api/v1/projects/chat/enrollments/*`。演示环境使用同一组权限和接口，保留已撤权的成员关系供管理员移除。

### 从选模型到核对交付

- [接入资格](src/consumption/access.ts)按用户组、实际型号、厂商、目标协议和指定渠道核对本人 Key 的有效分配。只有一个匹配项时预选，多把可用时由用户选择。显式指定的 Key 不可用时保留目标，等待用户重新选择。供给库存不决定消费授权。
- 从具体型号发起时，[Key 编辑器](src/consumption/KeyPanel.vue)只预选目标厂商。快捷扩展限于尚未分配该厂商且原有分配完整的有效 Key。保存前重读授权和修订，提交原分配和新增项，保存后核对有效分配。撤权、冲突或回执丢失时停止并提示核对，禁止重放。更换已有渠道须单独编辑。自用分组的创建和本人加入分别确认，取消入组会保留已创建的分组。
- [指南](src/resources/Guide.vue)对双协议型号默认展示 Claude Code，只有 Responses 时默认展示 Codex。配置只引用环境变量。接入目标和未提交的确认限于本次登录。用户主动[核对最近调用](src/resources/DeliveryCheck.vue)时查询本人近 15 分钟的 Key、型号、请求渠道及入口。实际渠道一致、协议结束、回执通过、终态成功写出且无写失败才确认交付。同一 Key 可能被多个客户端共用，任务结果需在客户端确认。
- Playground 中断后可把原问题放回空输入框。保留已收到的文字，未完成的问答不进入后续上下文。Mock 新调用保留发起时的分组、倍率和参考价，按已有单价组件模拟估值。旧样本保留原状态，模拟记录无真实扣款。

### 消费报价和历史

在模型页未选 Key 时，可按授权渠道比较价格。选定 Key 后，模型页、Key 编辑器和 Playground 使用本人 `GET /consumption` 的报价。官方原价保留币种，适用价格以积分 / 1M Tokens 展示。管理员在用户组中设置倍率，预览使用同一份官方参考字典。页面加载或主动刷新时读取报价，最终以请求准入时的快照为准。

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
