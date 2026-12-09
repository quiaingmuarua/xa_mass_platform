# XA Mass 4.16 Provider admission and cross-user execution

An administrator can grant a user `workerProvider` and configure one registered
Group to accept external Java WebSocket Workers. A Consumer uses its own Project
grant and Task ownership. The two users can belong to independent applications.
The release contains the Runtime, Worker SDK and Simulator archives and their
SHA256 sidecars. Follow the [promotion procedure](README.md#runtime-archive)
with a complete manual Proof CI on the exact merged commit.

## Upgrade

Back up the control plane using the existing [Release Preview procedure](../../doc/guide/operations/deploy.md#release-preview).
SQLite v5 initializes existing users with Provider admission disabled. When
updating a user, omitting the new field preserves its value. Old Worker identity
records and existing Basic Host connections keep their original coordinates.
The new admission path is opt-in. Use the same Group ID in the Server
(`xa.mass.worker-provider.group-id`) and the [Worker ingress](src/main/dist/examples/staging-ingress/README.md).
Keep the Adapter upstream on loopback. Verify trusted Hosts have reconnected
after deployment and retain their existing Group, credentials and inventory.

## Staging acceptance

1. Select an external supply Group or register a dedicated one with the
   `extension.worker.invoice.total` event. Bind its cohort TARGET Pool to the
   existing `staging-rpc` Project while preserving all its existing bindings.
   Provision a Consumer with access to that Project and a separate Provider
   with the new qualification and no Projects. Prepare a Consumer-owned raw
   channel with the blue and amber refill targets.
2. Use the published [independent consumer](../../integrations/independent-runtime/consumer/README.md)
   in two consecutive manual GCP runs on fresh runners. Keep the release and
   deployment identity, Task ID, two Worker IDs, per-run message IDs and Host
   receipt comparisons in the reports. Check the standing fleet and Staging
   Hourly Canary separately.
3. Enable the GCP schedule after both runs pass with stable Task and Worker
   identities and distinct per-run receipts. To stop new Provider connections,
   disable the Provider ingress branch and the GCP schedule. Existing sessions
   follow the Worker connection-control lifecycle. Reverting the control-plane
   schema requires the matched backup and release under the upgrade procedure.
