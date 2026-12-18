# XA Mass v4.27.0 · Dynamic Model Supply & XA LLM Workspace

动态模型供给、Provider 在线接入与 XA LLM 工作台升级

## What changed

- Discover models, try them in Playground and follow a Message ID into Usage.
  Resource views distinguish the model catalog, API channels, Provider instances,
  Hosts, sampled Workers and actual execution. Publishing a model and supplying
  it have independent lifecycles.
- Generate Host files and additive fragments locally in the browser. The Host
  CLI can check built-in files and export a redacted supply summary. Existing
  inline Providers continue to work. Channel mappings translate the selected
  model name at the upstream boundary.
- Run built-in Handlers alongside remote Workers. An optional managed Host lets
  authorized administrators add a channel and key, verify a disabled instance,
  enable it and drain it for maintenance. Verification can incur an upstream fee.
- Messages now defaults to 4 MiB per request and 32 MiB in flight. The request
  limit is configurable up to 32 MiB. Check the upstream context and memory
  available on every eligible Host before raising it.
- Pacer shortens candidate recycling in Groups with a supply shortage according
  to the active HOT Worker count. The ceiling remains 30 seconds. Execution
  leases and the Worker wire protocol are unchanged.

## Promotion

Run the complete manual Proof CI on the exact main commit. Require the Proof
Gate and independent consumers, including the Chat Release Consumer. Check
`.github/scripts/prepare_release.py --check` before tagging. Compare all four
ZIPs, two Provider images and six SHA-256 sidecars in the Draft with the
verified producers. Deploy only published assets.

## Upgrade from 4.26

1. Check the operation log and run this tag's `upgrade_host.py preflight`.
   Record current configuration hashes, both external Host inventories,
   connection IDs, model access and member creation settings. Keep the Redis
   scope, SQLite data, identities, Channel, leases and supply credentials.
2. Review explicit input limits. The in-flight budget must cover a maximum
   request. Re-render the ingress for the Messages size boundary, supply
   routes and role administration. Keep the existing gateway protections.
   Take a consistent private control-plane backup before creating custom roles.
   A 4.26 binary cannot load a directory containing additional roles.
3. For the existing external Basic installation keep both v4.24 Hosts.
   Use `upgrade_host.py upgrade --chat-external-host --dry-run` with the
   published Runtime, checksum and Proof coordinates. Omit `--llm-config`.
   Inspect the diff and validate Nginx with its service user. Repeat without
   `--dry-run`. Run a single Pacer per scope and retain the rollback point.
4. Update installed Runtime pins. Use `verify_upgrade.py --llm-deployment`
   with the deployment record and `--check-nginx`. Compare all verified Worker
   identities with the two actual Hosts. Check the standing fleet canary,
   browser login, resource views, both self-hosted Qwen models, Playground,
   personal Usage and final receipts. Existing external binaries retain their
   own limits. Use the v4.27 Host for the release-tested long-request path.
5. On failure while pending, roll back the activation and reconcile pins.
   Never replace current business data with older snapshots. After verification,
   accept the activation, archive sanitized evidence, update the Hourly
   baseline and clean up only the preceding installation and its recovery point.

## Optional managed supply

Online management is off by default. Enable it explicitly on a single Runtime
with a unique Host key and a private persistent directory. It is mutually
exclusive with the built-in startup file. Preserve the local encryption key
and encrypted state together. Confirm the fixed public HTTPS destination
before submitting a credential. Review supply interchangeability and user
access before enabling an instance. See the managed supply instructions in
`xa-llm/deployment/README.md` at this tag.
