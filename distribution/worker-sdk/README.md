# Worker SDK Distribution

Status: publishable XA Mass Worker SDK boundary.

This module packages the Worker and Runtime client libraries in the versioned
`xa-mass-worker-sdk-<version>.zip`. Its schema-v2 manifest lists six Maven
publications under `repository/` with group ID `com.xa.mass`. Use the version
and SHA256 recorded for the selected release.

| Application | Maven artifact | SDK dependencies |
| --- | --- | --- |
| Java 21 Worker Host | `xa-mass-java-worker` | Worker Core and Delivery Contract |
| Java 21 application calling Runtime | `xa-mass-runtime-client` | Uses the public HTTP API |
| Android Worker Host | `xa-mass-android-worker` | Worker Core and Delivery Contract |
| Android HTTP capability host | `xa-mass-android-capability-http` | Worker Core and Delivery Contract |

The common JARs are `xa-mass-worker-core` and `xa-mass-worker-delivery-contract`.
Use the packaged Maven repository for `com.xa.mass` coordinates and resolve
third-party dependencies from their normal repositories. The bundled
`examples/independent-runtime/` directory contains the Gradle wrapper, two
standalone Java applications and their runner. The [external consumer example](../../integrations/independent-runtime/consumer/README.md)
uses separate Consumer and Provider credentials with either the corresponding
Runtime archive and a test TLS gateway, or a deployment pinned to the same Release.

```powershell
.\gradlew.bat "-PxaMassVersion=<major.minor.patch>" `
  :distribution:worker-sdk:workerSdkDistributionTest
```

The resulting archive is
`build/distributions/xa-mass-worker-sdk-<version>.zip`. Its `repository/` directory
can be used as an ordinary Maven repository after the archive and manifest
have been verified by the consuming release resolver.

The focused distribution task copies the real [Android consumer](../../xa-android/README.md)
outside the checkout and assembles all four APKs from the ZIP. SDK archive/POM
checks remain here; the independent build checks actual resolved JAR/AAR hashes.
In CI, Candidate Distribution Archives produces the ZIP once and APK Assembly
performs that consumption build, avoiding an additional empty Android project.
The HTTP producer's root task path is `:android-capability-http`; its source
location and published coordinate are independent of that Gradle mapping.

Archive validation is owned by `python -m distribution.archive_tools sdk`.
Without `--consumer-project` it checks only publication bytes and metadata.
The Gradle distribution test supplies the standalone consumer explicitly. CI
performs the real Android build in APK Assembly. Distribution can also verify
schema-v1 archives, whose manifest lists the four Android-consumed publications.
New candidate archives and release promotion require schema v2. Android acceptance
checks the four dependencies actually resolved by each APK against the verified
ZIP. The independent Java applications resolve their own dependencies from that ZIP.
