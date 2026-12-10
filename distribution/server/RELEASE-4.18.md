# XA Mass 4.18 Chat Reference Workload

Use the existing published Runtime, SDK and Simulator archives and their
SHA-256 sidecars. The Chat companion comes from the same complete manual Proof
as those archives. The Chat Provider job's original attempt identifies
`xa-mass-chat-reference-deploy-<attempt>`. Download it to private staging.
Verify the release SHA, run ID, producer attempt and manifest before loading
its images. The host retains a private copy under the installed release.

## Retained-scope activation

Follow the [Release Preview upgrade](../../doc/guide/operations/deploy.md#release-preview).
Check the prior release, host ownership, deployment configuration and operation
log. The companion requires an amd64 host, Java 21, Docker Engine and Compose
v2, trusted Worker HTTPS/WSS ingress, and loopback ports 8080 and 8081. Check
capacity and install supported Docker packages in the maintenance window if needed.

For 4.18.0, use the repository's corrected [host operator](upgrade_host.py)
and its adjacent [bundle validator](chat_reference.py). The correction sets
the installed companion and Chat configuration ownership on Ubuntu. Use
the original verified deployment attachment as the bundle input.

Run `preflight`, then
`upgrade --dry-run` and `upgrade`. Supply the published Runtime ZIP and
checksum, tag, Release and asset IDs, successful run ID, current attempt and
job count. Pass the companion directory to `--chat-reference-bundle` and,
for a carried producer, its original attempt to `--chat-producer-attempt`.
Use the current Batch Checks config and retain the existing Redis scope,
runtime data and standing Worker credentials.

The optional companion adds the Chat Group and Matching resources, a private copy of
`ingress/private/worker.json`, and systemd dependencies of the Runtime. Compose
starts both loopback Providers. Three Worker JVMs wait for the Runtime and
their respective Providers. Startup failure restores the prior installation,
configuration, ingress and services and retains the recovery point.
An upgrade of a host with Chat enabled takes the companion for the new Release.

## Public acceptance

Run `verify_upgrade.py` with the expected standing Groups. Check the
observed commit against the operation record. Run one bounded acceptance of
the existing workload. Open the
management host's `/chat` with a Preview account authorized for `chat.use`
and the `chat` Project. The companion's Runtime drop-in adds
`chat.use` to the staging `admin` role at startup, including hosts that
imported their role catalog before Chat. Check Chinese streaming on both
models, same-session model switching, same-model continuation after pausing one Worker, and Stop.
Restore any paused Worker. Check the matching Worker, Provider, prefix and
SSE terminal through the external HTTPS path.

Record the installed tag, SHA, archive and image identities, observed
terminals and restore results. Record actual outcomes within the five-second
execution window. A complete receipt must verify sequence, UTF-8 byte count
and digest. Once public acceptance passes, close the operation and use the
standard cleanup with the verified active tag and this recovery point.
