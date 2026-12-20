"""Validate a single checkout's distributions and independently built SDK consumer."""

import os
from pathlib import Path
import sys
from types import SimpleNamespace

from archives import read, require, verified_runtime

sys.path.insert(0, str(Path(__file__).resolve().parents[2]))
from run_consumer import sdk_identity, validate_build


def verify(directory, root, commit):
    candidate = directory / "candidate.json"
    receipt = read(candidate)
    require(receipt["gitCommit"] == commit == os.getenv("GITHUB_SHA", commit), "Unexpected candidate commit")
    build = validate_build(directory)
    require(build["sdk"] == sdk_identity(receipt), "Different SDK producer")
    runtime = verified_runtime(
        SimpleNamespace(candidate=candidate, runtime_zip=directory / "runtime.zip"), root / "runtime"
    )
    return runtime, dict(
        runtime=runtime[2],
        sdk=build["sdk"],
        sdkJars=build["sdkJars"],
        gateway=build["gatewaySha256"],
        hostJarSha256=build["sha256"]["llm-worker.jar"],
        simulatorSha256=receipt["simulatorSha256"],
    )
