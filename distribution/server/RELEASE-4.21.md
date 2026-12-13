# XA Mass v4.21.0 · Streaming Workers and idle dispatch

Java 21 consumers can register a streaming Handler on the standard Java
WebSocket Worker. The SDK binds output and cancellation to one physical
execution, observes connection state and enables 20-second Ping only for
streaming Workers. The standalone XA LLM Host uses this SDK. TARGET now
retires superseded occurrences when the same Worker qualifies again in the
same bucket. Kernel still checks the exact candidate fence. The five-second
execution window, model selection, Q4_K_M weights and 2+1 topology are unchanged.

Promote the Runtime, Worker SDK, Simulator, independent Host and both linux/amd64
Provider archives from the complete manual Proof on the exact release commit.
Match the current run attempt and original producer attempts, the Preview Host
JAR, SDK, Runtime, consumer receipts and image digests. Download the Draft and
verify all six payloads against their SHA-256 sidecars and the receipts before
publishing. For a new installation follow the Runtime's examples/xa-llm/README.md.

## Existing external Basic deployment

For Release Preview upgrading from Runtime 4.20.0 and external Host 4.19.0,
check each machine's operation record, installation, running service, gateway
and disk space. Register each change in its machine's operations log. Prestage
only verified published assets. Record Worker identity digests and real model
activity before switching. A stale Host may be restarted once after recording
both sides of the connection. Preserve all users, access keys, roles, Project
grants, current Redis scope, SQLite stores and retention. No SMS migration or
credential change applies.

1. Use the release operator (upgrade_host.py with chat_reference.py) on the
   Runtime machine with global --backup-parent /var/backups/xa-mass. Run
   preflight and upgrade --dry-run --chat-external-host with the tag, archive,
   checksum, Release and asset IDs, Proof run, attempt, successful job count,
   reason and actor. Require detachLocalServices=false. Check ingress and nginx -t.
2. Keep a root-only recovery point on the resource machine for its installed
   Host, Compose, unit, configuration, existing Basic credential and prior image
   identities. Retain the old images. Stop only xa-mass-llm-worker.service and
   verify JVM exit. Run the Runtime upgrade without --dry-run under umask 022.
   The operator backs up configuration, local Redis and SQLite before activation.
   Keep one Pacer in the active scope. Leave public acceptance pending.
3. On the resource machine run the extracted Host's install.py as root with
   --assets pointing to both verified image archives. Supply no first-install
   options. Preserve worker.json, registration keys and Basic access. Confirm
   the running JAR, image identities, both loopback Providers and three original
   IDs, verified routes and model attributes. Respect cooldown before one
   additional Host restart if required.
4. Run verify_upgrade.py, an external finite Task, Messages and Batch Checks
   catalog checks, and the existing hourly canary after aligning its installed
   tag and commit. Use the designated keyless accept4 account with a temporary
   key for synthetic public acceptance. Temporarily grant operator access to
   the chat Project for model consumption. Revoke the key and restore the
   original grants on exit, checking for intervening changes. Check /llm,
   model switches, Stop and subsequent work. Run the manual staging baseline
   from xa-llm/acceptance. Preserve all outcomes and redact Worker IDs.
5. If normal service is unavailable, authorization breaks, a request is
   misrouted or a receipt is corrupt, stop the new Host, use rollback
   --backup-dir with the pending activation's exact recovery point if still
   switched, restore the previous Host files and Compose images and verify both
   services and the original IDs. Restore canary coordinates. Do not overwrite
   new data on binary rollback. If service works but idle binding fails or
   generations repeatedly end incomplete, keep the new deployment pending,
   preserve recovery points and investigate. A long response reaching its
   deadline alone is an observation.
6. After acceptance, record fingerprints and results on both machines and mark
   chatExternalHost.publicAcceptance=passed. Run cleanup --keep-tag v4.21.0
   --backup-dir for this activation only. Remove its temporary staging copies
   and Host recovery point. Preserve unrelated services, backups and evidence.
