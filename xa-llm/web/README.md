# XA LLM Web Workspace

`xa-llm/web` 是独立消费 `/api/v1/llm/*` 的前端工作台（与 `frontend/` 共享 Vite/Vitest 构建工具链和少量平台基础模块）。修改 XA LLM 页面通常**无需阅读后端 Java 源码**，直接以 OpenAPI 契约与下列自动化 Proof 为准。

## 1. 唯一契约与代码边界

- **API 真相源**：[openapi.json](../../frontend/public/reference/openapi.json)（完整声明全部 `/api/v1/llm/*` 路径与 DTO Schema）。
- 模型库按型号匹配、官方请求名匹配、缺价和身份冲突筛选。厂商内的唯一官方请求名只用于[价格查找](../README.md#historical-usage-and-standard-value)，保持实际模型和渠道映射不变。
- **唯一 HTTP 边界**：业务域统一通过 [shared/api.ts](src/shared/api.ts) 的 `useWorkspaceApi()` / `apiTransportKey` 发起请求，禁止在业务组件内新增 `if (demo)` 双轨或直接引用 `preview/`。
- **架构护栏**：[architecture.test.ts](tests/architecture.test.ts) 强制校验领域依赖方向、无环、类型化 `InjectionKey`、`preview/` 隔离与主控台 `@/` 白名单；[openapi-contract.test.ts](tests/openapi-contract.test.ts) 校验路径、Zod Schema 与 [preview/transport.ts](src/preview/transport.ts) 对齐。
- **平台观测边界**：`scheduling/` 与 `shared/observations.ts` 消费 XA Mass 平台观测接口（`@/runtime-viewer/*`）；消费/管理类页面（`consumption/`、`supply/`、`members/`、`usage/`、`chat/`、`resources/`）仅依赖 `/api/v1/llm/*`。

### 消费报价和历史

在模型页未选 Key 时，可按授权渠道比较价格。选定 Key 后，模型页、Key 编辑器和 Playground 使用本人 `GET /consumption` 的报价。价格以 USD / 1M Tokens 展示。管理员在用户组中设置倍率，预览使用同一份官方参考字典。页面加载或主动刷新时读取报价，最终以请求准入时的快照为准。

[美元定点计算](src/shared/pricing.ts)负责四种单价和逐项金额的精确展示。使用情况默认展示实际消费与官方标准价值，明细和追踪使用当次调用的历史快照。全局按建组身份下钻，改名保持连续，同 ID 重建分开统计。旧记录显示历史未启用，和免费、未计价区分。口径见[历史调用](../README.md#historical-usage-and-standard-value)。

从 Playground 打开「查看本次调用」时，历史写入可能还在提交。首次按 Message ID 查询本人明细为空时，页面短暂等待后用新快照再查一次。切换页面、身份或筛选后停止，仍查不到则提示手动刷新。只读历史，不重新发送模型请求。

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
