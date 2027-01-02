# 本地体验：快速启动

Status: current source and packaged entry guide.

第一次体验使用 Preview：它启动一个 Server/Adapter 进程和独立 Java Worker Host，
同时启用三个业务场景。先在本地启动真实 Server／Worker 链路，再做[第一个 MD5 检查任务](first-task.md)。

## 准备环境

在仓库根目录执行命令。源码构建需要 Java 21、Python 3.11+、Node 22.19 至 24.x，
以及 Corepack 或 pnpm 11.9.0。Gradle 使用仓库 wrapper。准备可访问的 Redis 7；
启动器不会安装、启动或停止 Redis。完整要求由
[Preview delivery](../../distribution/server/PREVIEW.md#source-launch)维护。

默认含 XA LLM 独立 Host 的 Preview 还需要 Nginx（含 HTTP/2 和 auth_request）、OpenSSL 和 JDK keytool。
启动器会打印同源的 `Preview Console` 和 `Preview XA LLM` 地址。
本机可直接用 HTTP 管理个人 Key 和使用 Playground。保留的 HTTPS 入口供网关验收使用。

启动前按[数据库操作指南](../../distribution/server/POSTGRESQL.md)初始化 PostgreSQL 17，
配置 Runtime 连接和对应的 `XA_MASS_REDIS_SCOPE`。首次体验用 `init development preview` 一次性导入开发账号和 Preview 检查配置。已有部署直接复用。

```powershell
python -m pip install -r distribution/server/requirements-preview.txt
python run_local_runtime.py --profile preview
```

如果 Redis 不在默认的 `127.0.0.1:6379/15`，显式传入 `--redis-url`。
启动器会构建当前代码、打印最终进程坐标，并在就绪后输出 `Ready` 与日志目录。
先解决终端报告的启动错误，不要对已有端口上的其他服务强制关停。

## 打开页面

打开 [Console](http://127.0.0.1:18500) 登录，在同一标签页切换到
[XA LLM](http://127.0.0.1:18500/llm/) 可复用登录身份。
需要查看模拟设备时，打开[设备模拟控制台](http://127.0.0.1:18504/lab)。
修改端口时以启动输出为准。

1. 在 Console 输入访问密钥登录。本地内置目录的公开开发密钥是管理员 `xak_dev_1000`、
   用户 A `xak_dev_1001` 和用户 B `xak_dev_1002`，启动输出也会打印管理员密钥。
2. 管理员可以观察 Runtime、管理用户和积分 余额；普通用户按 Project 授权管理自己的业务任务。
3. 打开“批量检查”，确认可以读取检查能力，然后按[第一个任务](first-task.md)执行。

这些公开开发密钥仅用于本机演示。开发账号导入 PostgreSQL 后，管理员可按权限管理用户。
在已启用成员开通的 Preview 中，先为用户组授权 `preview-fixture` 渠道，再把成员加入该组。
成员登录后在「个人 API Key」签发并保存个人 Key，明确带入 Playground，选择 `preview-chat` 发送文本消息。
已有 Key 可直接粘贴，刷新后需要重新输入。默认模拟上游只做文本对话。要运行 Agent 任务，请使用支持工具调用的授权型号。
外部部署使用独立凭据和 HTTPS 门户，见
[Frontend 登录与访问](../../frontend/README.md#access-key-login-and-access)和
[Server 用户目录](../../server_jvm/README.md#user-directory-and-access-keys)。

## 首次启动和再次启动

Preview 默认启动 60 个 Demo Worker、App A/B 各 20 个 Worker；配置和完整清理规则
属于 [Preview inventory](../../distribution/server/PREVIEW.md#inventory-and-process-lifecycle)。
启动成功首先证明身份与连接，不等于所有 Worker 已满足某个 Pool 的资格，也不等于
业务 Handler 已执行成功。

默认 Preview 复用已配置的 PostgreSQL 与 Redis。跨重启使用同一个部署和 scope。
Batch Checks 的已保存配置保存在 PostgreSQL，重启不会用 seed 覆盖。

在启动终端按 Ctrl+C 正常退出。启动器关闭自己拥有的进程；明确指定的 scope、
Worker inventory 和业务配置仍按各自 Owner 的规则保留。不要通过删除整个 Redis
数据库来“重置演示”。

## 其他入口

- 已有 Runtime/Preview ZIP：使用[包内启动](operations/deploy.md#从发行包启动)。
- 需要 Batch Checks／Messages：使用 `--profile consumer` 和[两业务外部配置样例](../../distribution/server/src/main/dist/examples/consumer-business/README.md)，Worker 单独接入。
- 只需要 Server/Adapter：consumer 的外部 YAML 显式关闭 `batch-checks.enabled` 和 `messages.enabled`；纯平台也可使用 `--profile default`。
- 只看页面：公开 Mock 演示不需要 Redis 或 Worker；其显示不能作为真实执行证据。
- Android 或混合 Worker：使用[部署指南](operations/deploy.md)，沿用已有设备和独立 APK。
