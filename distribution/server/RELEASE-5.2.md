# XA Mass v5.2.0 · External Host stepped retries and deployment handoff

从 v5.1.0 升级时复用现有 PostgreSQL 17、Redis Scope、部署配置、主密钥和注册坐标，无新增数据库迁移。本版本为外部 LLM Worker Host 引入阶梯重连退避，保持已核准远程 Host 在有界抽样下可见，并完善随包离线部署指引、Host 断连诊断与确认式调用验收。建议在维护窗口内先逐台升级外部 LLM Host，再按目标包的 DEPLOY.md 升级 Runtime。

## What changes

- External LLM Worker Hosts (`xa-mass-llm-worker-host-5.2.0.zip`) apply stepped
  retries to registration, Manager and WebSocket reconnects (up to 100 attempts,
  5 failures per step starting at 500 ms, resetting after a 10 s stable
  connection). Existing v5.1.0 Hosts remain compatible, and upgrading their
  standalone `llm-worker.jar` adopts the new retry window.
- The XA LLM Remote Hosts view keeps approved Hosts visible across bounded
  Worker samples, distinguishes approval-only entries from observed supply and
  lets operators expand the sample on demand.
- `xa-mass deploy` reports per-Host shortfalls (`actual.hosts`), pending
  entrypoint counts and verified channels, and proposes one unambiguous
  Native + streaming Playground call pair for explicit confirmation with
  `--accept-calls CODE` (or `--accept-calls NATIVE_ID PLAYGROUND_ID`). Existing
  file-based automation using private `calls.json` remains supported.
- The Runtime ZIP ships `DEPLOY.md` and `examples/xa-llm/README.md` with
  self-contained offline operator guidance, strict Worker inventory review steps
  and verified local links. The Release publishes the Runtime, Worker SDK,
  Worker Simulator, standalone external LLM Host and both reference Qwen
  archives with SHA-256 sidecars.

## Upgrade an existing v5.1.0 deployment

1. Download the verified Release ZIPs and SHA-256 sidecars. Verify checksums
   and check the version and commit in `manifest.json`. Preserve the existing
   PostgreSQL 17 database, Redis scope, service names, roots, independent
   master key, credentials and Worker registration coordinates.
2. To adopt stepped retries before Runtime maintenance, verify zero in-flight
   calls on each external LLM Host and update its standalone `llm-worker.jar`
   one Host at a time from the verified Host ZIP. Preserve `worker.json`,
   credentials, `hostKey` and service ownership, and confirm each Host recovers
   at the Runtime before moving to the next.
3. Extract the verified Runtime ZIP into a new executable directory on the
   Runtime host and run with your existing configuration path:

       CONFIG=/etc/xa-mass/deployment.yaml
       ./xa-mass deploy --version v5.2.0 --config "$CONFIG" --dry-run
       ./xa-mass deploy --version v5.2.0 --config "$CONFIG"
       ./xa-mass status --config "$CONFIG"

   For GCP Release Preview keep `applications.llm.refresh-model-reference: true`
   so Prepare refreshes and pins the validated models.dev snapshot before Drain.
4. For XA LLM expect `pending_acceptance` while normal traffic is restricted.
   Check the restricted console, Remote Hosts, approvals, groups and existing
   Usage. With authorization, complete one Native call and one streaming
   Playground call using the same ordinary member and personal Key. Never replay
   a request with an uncertain result.
5. Rerun the same `deploy` command. Review the verified pair returned under
   `CONFIRM_CALLS` (entrypoint, model, channel, UTC start time and Message ID
   digest), then confirm with `--accept-calls CODE` (or
   `--accept-calls NATIVE_ID PLAYGROUND_ID` when multiple calls match) to open
   traffic.
6. Run `status`, verify public access and external Host recovery, revoke any
   temporary acceptance Key and verify discovery rejects it, then repeat the
   unchanged `deploy` command and confirm `NO_CHANGE` with the same
   `runtimePid` and no new calls or backup.

## If an upgrade stops

Read `status`, inspect the reported cause and rerun the same command. On a
Worker shortfall compare `actual.hosts` with the reviewed inventory and check
the affected Host's `statusFile` and `systemctl status xa-mass-llm-worker.service`.
Keep admission restricted until all required checks pass. Never clear a live
ownership marker, reset PostgreSQL or Redis, or lower acceptance checks.
