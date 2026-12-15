"""Validate a single checkout's distributions and independently built SDK consumer."""

from contextlib import contextmanager
import json
import os
from pathlib import Path
import sys
import tempfile
from types import SimpleNamespace

from archives import read, require, verified_runtime
from redis_witness import isolated_redis
from . import measurement

sys.path.insert(0, str(measurement.ROOT / "xa-llm"))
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


@contextmanager
def source_assets(directory, output):
    metadata = measurement.environment()
    with tempfile.TemporaryDirectory(prefix="xa-source-assets-") as tmp:
        root = Path(tmp)
        runtime, metadata["releases"] = verify(directory, root, metadata["commit"])
        with isolated_redis(root, measurement.perf.REDIS_IMAGE) as (client, _):
            metadata["calibration"] = measurement.calibrate(client, root)
        (output / "environment.json").write_text(json.dumps(metadata, indent=2, allow_nan=False) + "\n")
        yield SimpleNamespace(runtime=runtime, gateway=directory / "gateway", host=directory / "host")
