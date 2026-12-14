# XA Mass v4.23.0 · shared LLM inventory and direct providers

Run complete manual Proof on the exact release commit. Check the latest Gate,
original attempts and consumption receipts for Runtime, SDK, Preview, Simulator,
generic LLM Host and the dual Qwen installation. Verify all six Draft payloads
and their SHA-256 sidecars before publishing. A separate mixed deployment consumes
the 4.23 Runtime and both original 4.22 Host JARs. Keep their commits and hashes
separate in the [public evidence](../../xa-llm/acceptance/README.md#public-development-session).

## Upgrade from 4.22

1. Read operation logs, installation records and the current verified route union.
   Preserve outstanding recovery points, users, key grants, Redis scope, stable
   Host coordinates, deployment data and the 4.22 Basic entry. Save private copies
   of the current Runtime and Lab configuration before the switch. Check each
   direct subscription and key locally on the supply machine.
2. Use the operator from the release commit. Run preflight and dry-run before
   upgrading with `--chat-external-host --llm-config <private-json>`. Provide the
   complete intended catalog including existing models. Example for a small fleet:

   ```json
   {"defaultModel":"qwen3-0.6b","candidateCount":32,"executionLeaseSeconds":60,
    "models":[{"id":"qwen3-0.6b"},{"id":"qwen3-1.7b"},
              {"id":"deepseek-flash","allowed-user-ids":["1000"]},
              {"id":"claude-haiku-5-5","allowed-user-ids":["1000"],"coding-only":true}]}
   ```

3. Confirm no local services are detached. Drain the old Messages Channel,
   stop the previous Runtime and switch atomically. Keep one Pacer per scope.
   The first inference prepares project-rpc-llm-inference with one empty-target
   refill. Keep the old parked project-rpc-llm-models for rollback. Catalog edits
   do not change the new descriptor. Changing candidateCount requires reassembly.
4. Verify existing IDs and Qwen requests before adding direct Providers. Run
   `java -jar llm-worker.jar --config worker.json --check` on the staged configuration
   using the service account and the original 4.22 JAR. Replace the Lab config
   atomically, restart only this Host and inspect registered properties and
   verified connections. Keep upstream keys on the Lab machine.
5. Run verify_upgrade, the ordinary staging canary, Qwen baseline and authorized
   coding checks. On a critical failure restore the Lab config first, then use
   the operator recovery point to roll back Runtime. Verify the old five IDs
   and service. Never overwrite newer user data. Isolate failed new Providers
   independently. Withhold admission and supply for unverified billing sources.
   Retain pending evidence and recovery points. Run cleanup only after acceptance.
