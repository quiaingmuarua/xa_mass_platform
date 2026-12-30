#!/usr/bin/env bash
# Both callers provide a verified Host and an installed Chromium in this run.
set -euo pipefail
version=$(python distribution/release_metadata.py)
zip="build/standard-runtime/xa-mass-server-runtime-$version.zip"
[[ "$RUNTIME_SHA" =~ ^[a-f0-9]{64}$ && -f "$1" ]]
echo "$RUNTIME_SHA  $zip" | sha256sum -c -
sudo unshare -n -- env PATH="$PATH" JAVA_HOME="$JAVA_HOME" PLAYWRIGHT_BROWSERS_PATH="$PLAYWRIGHT_BROWSERS_PATH" \
  bash -ec 'ip link set lo up; exec "$@"' _ python -B -u xa-llm/acceptance/usage_proof.py \
  --runtime-zip "$zip" --host-jar "$1"
