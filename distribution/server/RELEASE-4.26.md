# XA Mass v4.26.0 · Independent XA LLM site, usage and streaming

XA Mass Console at `/` and XA LLM at `/llm/` share one Runtime, the existing
identity directory and the current tab's key. Use `/api/v1/llm` as the
Anthropic Messages base URL. Legacy links including `/chat` still work.
The new site has its own login, Playground, provider views and personal usage.
Server now owns local streaming RPC consumption and receipt verification.
There is no Worker protocol migration.

Usage is enabled by default. Counters, recent calls and Provider preferences
are process-local and start fresh on restart. Public availability of a model
still requires an eligible Worker and a successful request.

## Promotion

Run the complete manual Proof CI on the exact main commit. Verify its Gate,
producer attempts, independent Runtime and SDK consumption, two sites,
external Host, shared capacity and both Qwen receipts. Run
`.github/scripts/prepare_release.py --check` for that commit before tagging.
Compare the Draft's four ZIPs, two image archives and six SHA-256 files with
the verified artifacts before publishing. Install only published bytes.

## Upgrade from 4.25

1. Read the operation log and use this tag's Distribution tools. Match the
   preflight report to the installation and both external Hosts. Preserve
   existing v4.24 Hosts, models, keys, permissions, scope, Worker identities,
   Channel, leases and stock. Record the complete Worker set before switching.
2. XA LLM now validates the effective TARGET binding and real queries at
   startup. Check chat-workers, worker.chat.model and chat-model-target.
   Require the Worker array chat.models for model. Affinity needs both required
   Worker scalars llm.hostKey and llm.providerId. Invalid declarations stop
   the shared Runtime even with no connected Workers.
3. Keep member creation off. Enabling member-creation-enabled later adds two
   persistent roles to a writable directory. A two-role binary cannot load
   that directory even after disabling creation. Before opting in, stop writes
   and back up the directory or entire control-plane SQLite with WAL. A future
   downgrade requires the matching backup and reconciliation of all subsequent
   changes, including revoked keys, before reopening access.
4. Use upgrade_host.py upgrade --chat-external-host --dry-run with the published
   Runtime and Proof coordinates. Omit --llm-config. Review the two HTML entry
   points, exact deep links, Usage GET and Members POST in the rendered ingress.
   Keep TLS, authentication and limits. Test Nginx with its service user.
5. Repeat without --dry-run. Retain the private recovery point and run only
   one Pacer in the scope. Activate the installed Release pins. Run
   verify_upgrade.py with --llm-deployment and --check-nginx. Compare both
   Hosts to the verified Runtime identities, run the standing fleet canary,
   and check public browser login, both self-hosted Qwen models, Playground,
   Usage and execution receipts. Keep separate evidence of native completion,
   receipt and delivery. No paid inference is required for this upgrade.
6. While pending, use rollback on a failed activation and restore the deployment
   pins. Never restore old Redis or SQLite snapshots over newer business data.
   After successful verification, explicitly accept the activation, archive
   sanitized evidence and update the evaluation baseline. Then clean up only
   the preceding installation and this upgrade's recovery point.
