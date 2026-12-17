# XA Mass v4.25.0 · XA LLM model discovery and explicit aliases

Claude Desktop and SDK clients can discover authorized models with
`GET /api/v1/llm/v1/models`. Configure a Gateway base URL ending in
`/api/v1/llm` and a per-user XA Mass Consumer key with Bearer authentication.
Test connection can issue a billable inference. Desktop may filter IDs and
display a Claude name even when the selected route calls another model.

Optional exact `aliases` under each LLM model default to none. They share the
actual model's grants, coding restrictions, Provider preference and Worker
capacity. An alias changes only the top-level request model. Check
`X-XA-Requested-Model`, `X-XA-Resolved-Model` and the original supplier response.
Tell users the actual destination and billing model before they send data.
No automatic fallback or wildcard mapping is enabled.

## Promotion

Use the latest full manual Proof on the exact main commit. Check the Gate,
original artifact attempts, independent Runtime and SDK consumers, discovery,
shared capacity and both real Qwen receipts. Verify the four ZIPs, two image
archives and all six SHA-256 sidecars before publishing the Draft. Install
only published bytes.

## Upgrade from 4.24

1. Check operations and identities before the maintenance window. Preserve
   the Redis scope, parked Tasks, control plane, keys, ACLs, Host coordinates
   and current images. Existing 4.24 independent Hosts support canonical model
   IDs and Provider metadata. Check running fingerprints and Worker identities
   against the installation record. Do not infer Host version from the Runtime.
2. Use this tag's `upgrade_host.py` with `--chat-external-host`. With an explicit
   deployment Channel, `--llm-config` can set aliases alone. Supply a JSON
   object with a `models` array of all existing IDs in order, each with `id`
   and its desired `aliases` array. An empty array clears that model's aliases.
   Omit the file to keep the current configuration. Keep the Channel, stock,
   leases and session limits unchanged.
3. Run preflight and dry-run. Check the exact GET route and preserved origin,
   authorization and rate controls. Keep the operator's private recovery point.
   Activate one Runtime in the existing scope. Reconcile all connected channels
   with both Hosts, verify grants, pagination, model selection, Console, Qwen
   streams and receipts, then run the upgrade verifier and standing fleet canary.
4. Assess Desktop HTTPS on the real trusted endpoint separately from local
   protocol evidence. Keep the client's certificate checks enabled. Any live
   inference needs its own authorized budget, including automatic requests.
   Refresh deployment pins and record results, limits and any open issues.
   While acceptance is pending, use the operator's rollback for a failed
   cutover. Never restore older business data over newer writes. Clean only
   this upgrade's retired installation and backup after acceptance.
