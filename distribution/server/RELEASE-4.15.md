# XA Mass 4.15 release and consumer contract

4.15 introduces independent Java Worker and caller consumption. Release
promotion uses the three archives and three SHA256 sidecars from complete
manual Proof CI on the exact merged commit. Manifest schemas are Runtime 6,
SDK 2 and Simulator 3. Publish the verified bytes under their matching tag.

## Java and Android consumers

The existing SDK ZIP now contains six Maven coordinates and a runnable pair
of Java 21 consumer projects. Java Workers use `com.xa.mass:xa-mass-java-worker`
and callers use `com.xa.mass:xa-mass-runtime-client`. Both pin the SDK archive
version. The [SDK distribution](../worker-sdk/README.md) owns its Maven
inventory and validation. The [consumer example](../../integrations/independent-runtime/consumer/README.md)
contains the exact download and run commands.

Android applications continue to resolve their original four-module closure.
Upgrade Android archive preparation and verification tools together when moving
to SDK v2. Updated readers also accept the original schema-1 four-module SDK.
The new methods on the Java Runtime client call the existing management and
raw RPC endpoints. Existing installations retain their data and configuration.
The independent proof uses temporary data and needs no change to any staging host.

## Acceptance and publication

1. Build the release-versioned candidate ZIP set. In **Runtime And Worker SDK
   Distribution**, run the consumer packaged in that SDK against the exact
   candidate Runtime. Android APK Assembly independently checks its dependency
   closure. Preserve hashes and run evidence from the complete manual proof.
2. Follow the existing exact-tag promotion workflow to create the draft from
   those candidates. Verify all three ZIPs and sidecars and publish the draft.
3. Dispatch **Independent Runtime Consumer Nightly** with the published tag.
   Its release and consumer reports identify the Release, commit, two archive
   hashes, executing Workers and cleanup. Scheduled runs subsequently consume
   the latest stable immutable Release at 02:43 Asia/Shanghai.
