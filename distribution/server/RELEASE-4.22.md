# XA Mass v4.22.0 · Messages and standalone model resources

Publish the Runtime, Java Worker SDK, Simulator, generic LLM Worker Host and both
linux/amd64 Qwen archives with SHA-256 sidecars. Use the exact release commit's
complete manual Proof. Match the latest attempt, original producer attempts,
Preview JAR, SDK, independent TLS consumer and dual Qwen installation receipts.
Verify all six downloaded Draft payloads before publishing.

## Upgrade from 4.21

This release replaces Chat Turns and the private client with Anthropic Messages.
Use the Console origin plus `/api/v1/llm` as the SDK base URL. Only the Console
and public application routes belong on that origin. Workers still prepare and
connect through the Worker origin. Use the [deployment guide](../../xa-llm/deployment/README.md)
for new installations.

1. Read each machine's operation log and installation records. Check active
   services, exact fingerprints, verified Worker identities, disk space and
   both earlier recovery points. Keep the pending 4.21 results as historical
   evidence. Preserve users, keys, data directories, Group and Redis scope.
   Stage published assets only. Prepare separate private Host recovery points
   for configuration, credentials, unit, installation and image identities.
2. For the installed external Basic pair, pass `--chat-external-host --llm-config <json>`
   to the release operator's `upgrade`. Use a private input like the following,
   including the full approved catalog on the first start. Each entry expresses
   a refill target. The existing Group uses a 60-second lease. Other Groups
   keep their own settings.

   ```json
   {"defaultModel":"qwen3-0.6b","executionLeaseSeconds":60,
    "models":[{"id":"qwen3-0.6b","refill-count":2},{"id":"qwen3-1.7b","refill-count":1}]}
   ```

   Run preflight and dry-run with the version, archive checksum, release and
   asset IDs, Proof coordinates, reason and actor. Require verified external
   files, no local detach, approved models, basic mode, collection matching
   and a clean Nginx check. The migration replaces the known 4.21 declaration
   and grants chat.use to the administrator role only. Check effective callers.
   A later catalog change needs explicit RPC channel reassembly.
3. Stop the old external JVM, confirm route removal and activate with the same
   arguments without dry-run. Keep one Pacer. The release operator snapshots
   the old declaration before replacing it. Keep the new activation pending.
   Migrate private Host inputs before running reference/install.py. Each old
   model becomes a singleton models array. Change the loopback URLs explicitly
   to /v1/messages and enable awaitHealth. Keep the original Host key, Provider
   IDs, ordinals, Basic identity and status path. Run the new JAR's offline check.
   Verify three original IDs and both real models before starting further Hosts.
4. Install only the generic ZIP on each additional trusted machine. Use unique
   Basic credentials under the same realm, a private configuration, the packaged
   systemd service and outbound HTTPS/WSS. Keep upstream keys local. Check both
   the local snapshots and the verified Runtime union. Run verify_upgrade.py,
   a finite Task, other product checks and the aligned hourly canary. Check the
   Console and [public baseline](../../xa-llm/acceptance/README.md#run-the-public-baseline).
   Revoke temporary keys and restore temporary grants even on failure.
5. If service, authorization, routing or receipt integrity fails, stop new Hosts
   first and confirm route removal. Use rollback with this activation's backup,
   restore the earlier reference Host, gateway credentials and canary coordinates,
   and verify the original deployment. Keep newly written data. If only an
   additional Host fails, isolate it. Keep inconclusive upstream or idle results
   pending with recovery points and redacted evidence. After full acceptance
   mark the activation passed and run cleanup with the exact tag and backup
   for this switch only. Never relabel a previous pending result as passed.
