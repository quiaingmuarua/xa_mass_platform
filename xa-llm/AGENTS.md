# XA LLM 应用协作约定

本约定适用于 `xa-llm/`，继承[仓库根协作约定](../AGENTS.md)。XA LLM 是消费 XA Mass 执行能力的模型资源调度应用。Chat 是首个业务入口，双 Qwen3 是当前参考资源。构建、运行和证据入口见[应用 README](README.md)。

## 应用可以决定什么

应用负责表达本轮需要的模型、声明 Worker 能力、把 Provider 的实际并行槽映射到副本，并组织对话历史、解释模型上游的 SSE、呈现执行者和终态。两个副本共享一个 Provider 时，判断容量要看该 Provider 的实际槽位。界面可以围绕这些问题演进。回答质量排名、Gateway 路由和 Coding Agent 工具链需要各自明确的业务需求。

## 平台与应用的分工

Server 和 Transport 支持流式执行。Server 负责已授权执行与路由的关联，Transport 沿已核验连接交付命令、增量、取消和终态证据。消息角色、历史、模型 ID 的含义和模型 Provider 的响应格式都由应用解释。Boot 同进程装配 Chat API 不改变这条边界。Matching 对通用属性和查询给出候选，Pacer 调度，Kernel 决定精确领取。

Python 客户端与 CLI 归 [client](client/README.md)，图形调试入口归 web。两者使用同一套 Chat HTTP/SSE 合同。消费者只需 Runtime 地址和获授权的用户 Key。Worker 注册凭据和模型上游凭据留在供给端。客户端不依赖平台源码、管理接口或验收夹具。

## 从故障找到 Owner

- 选错模型，先对照 Chat 请求、模型查询和 Worker 实际声明。只有通用资源查询表达不了需求时，才把具体用例交给 Matching Owner。
- Stop 已送达正确 Worker，上游仍在生成，查 Host 取消的是哪一次模型请求。取消送到错误连接，沿 Server 的执行绑定与 Transport 的投递查。
- 用户看到的流终态有疑问，先区分 DELETE 应答、原始流终态和本地读取错误。客户端保留已收到的前缀，不重放结果未知的请求。验收要用实际安装的 wheel，并独立核对服务端与 Provider 证据。
- 核对实际派发时，用本轮回执的 Worker ID、Runtime 核验的模型属性及对应 Provider 的推理计数相互印证。进程启动或本地 socket 打开只能说明其中一步。
- 修改应用时先走对应的本地验收。独立构建使用选定的 SDK 制品，平台可以用候选 SDK 运行同一应用。公共契约确有缺口时，用失败用例说明需要哪个 Owner 提供什么能力。
