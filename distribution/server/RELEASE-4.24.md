# XA Mass v4.24.0 · shared streaming resources and Provider placement

This release batches Result observation, shares the Java Host runtime across
replicas and retires exactly recycled candidate generations. XA LLM adds
bounded input and session settings, weighted ready-stock selection for standard
Messages, and optional Host-scoped Provider affinity. The Console groups
channels by Provider. Its configuration and deletion previews cannot write.

Run the complete manual Proof against the exact main commit. Verify the Gate,
producer attempts, independent consumption and dual Qwen receipts. Check the
six Draft assets and their SHA-256 sidecars before publication. Use only
published, verified bytes for the installation.

## Upgrade from 4.23

1. Read all three operation logs and installation records. Record the eight
   original Worker identities and verified routes. Preserve earlier recovery
   points. Create private root-only backups of each Host installation, unit and
   configuration. Preserve the Runtime operator backup, including ingress,
   Redis and consistent SQLite backups. Retain the existing scope, application
   data, keys, Basic access, model ACLs, user grants and registration coordinates.
   Leave the installed Qwen images, Simulator and Magpie unchanged.
2. Use the release commit's `upgrade_host.py`. Preflight and dry-run the standard
   Runtime upgrade with `--chat-external-host --llm-config cutover.json`. For this
   trusted deployment use the following complete cutover input.

   ```json
   {"channelId":"project-rpc-llm-staging","candidateCount":256,"providerAffinity":true}
   ```

   This changes only the inference Task identity, shared inventory target and
   required Host and Provider dimensions. The 64 application sessions, 256 KiB
   request limit and 60 s lease remain. Verify the effective overlay and
   existing gateway capacity. Never replace the registered Task descriptor.
3. Coordinate outside scheduled work. Let the original inference Task drain
   and park. Preserve it for rollback. Stage the published independent Host kit
   on both machines. Check each existing configuration offline as the service
   user. Stop only the LLM Host services during the Runtime switch. Use the
   operator to activate the Runtime with one Pacer in this scope. Switch the
   two Host installations and start with the original three and five replicas.
   Verify all eight IDs, real connections, capabilities, access restrictions
   and both Qwen streams before expanding supply.
4. Increase only the Lab DeepSeek Provider's `maxParallel` in checked, atomic
   steps to 200. Verify process limits, resources, identity continuity, route
   and property coverage and continued small-model dispatch at each step.
   Confirm all 206 LLM channels, including the three Qwen channels. Do not
   infer upstream quota or concurrent inference throughput from connections.
   No additional paid inference is part of this upgrade. Refresh the Hourly
   identity pins from verified observations without changing its budget or
   cadence. Update the staging release pin. Verify the Console, run
   `verify_upgrade.py` and check the standing fleet canary and normal traffic.
5. If expansion alone fails, revert the Lab configuration to the verified
   eight-channel topology. For a failed cutover, stop the new Hosts, restore
   their original installations and private configurations, use the operator
   rollback and restart the original Hosts. Recheck identities and service.
   Never restore older user or business data over newer writes. Retain
   recovery points for pending work. Follow the operator's cleanup procedure
   only after acceptance and update the machine records.
