"""Build a clean source input set. Run from a checkout, before the measurement process."""

import argparse
import os
from pathlib import Path
import re
import shutil
import subprocess
import sys
import tempfile
import zipfile


from archives import digest, read, require

ROOT = Path(__file__).resolve().parents[2]


def prepare(directory):
    def run(*args):
        subprocess.run(
            args,
            check=True,
            cwd=ROOT,
            env=dict(
                os.environ, GRADLE_OPTS="-Dorg.gradle.daemon=false", XA_MASS_PYTHON_EXECUTABLE=sys.executable
            ),
        )

    directory = directory.resolve()
    commit = subprocess.check_output(["git", "rev-parse", "HEAD"], cwd=ROOT, text=True).strip()
    require(commit == os.getenv("GITHUB_SHA", commit), "Checkout differs from workflow commit")
    version = subprocess.check_output([sys.executable, ROOT / "distribution/release_metadata.py"],
                                      cwd=ROOT, text=True).strip()
    require(re.fullmatch(r"\d+\.\d+\.\d+", version), "Unexpected distribution version")
    directory.mkdir(parents=True, exist_ok=False)
    gradle = (str(ROOT / "gradlew.bat"),) if os.name == "nt" else ("sh", "./gradlew")
    run(
        *gradle,
        "--no-daemon",
        ":distribution:server:distZip",
        ":distribution:worker-sdk:distZip",
        ":distribution:worker-simulator:distZip",
        ":integrations:worker-call-performance:installDist",
        f"-PxaMassVersion={version}",
    )
    data = ROOT / "distribution"
    runtime = data / "server" / "build/distributions" / f"xa-mass-server-runtime-{version}.zip"
    sdk = data / "worker-sdk" / "build/distributions" / f"xa-mass-worker-sdk-{version}.zip"
    sim = data / "worker-simulator" / "build/distributions" / f"xa-mass-worker-simulator-{version}.zip"
    run(
        sys.executable,
        ".github/scripts/prepare_distribution_candidate.py",
        "--runtime-archive",
        runtime,
        "--sdk-archive",
        sdk,
        "--simulator-archive",
        sim,
        "--commit",
        commit,
        "--version",
        version,
        "--output-dir",
        directory,
    )
    candidate = directory / "candidate.json"
    receipt = read(candidate)
    require(receipt["simulatorSha256"] == digest(sim), "Simulator changed")
    shutil.copyfile(runtime, directory / "runtime.zip")
    require(digest(directory / "runtime.zip") == receipt["archives"]["runtime"]["sha256"], "Runtime changed")
    with tempfile.TemporaryDirectory(prefix="challenge-host-") as tmp:
        archive = Path(tmp) / "app.zip"
        run("git", "archive", "--format=zip", "-o", archive, commit, "xa-llm")
        with zipfile.ZipFile(archive) as bundle:
            bundle.extractall(tmp)
        run(
            sys.executable,
            Path(tmp) / "xa-llm/run_consumer.py",
            "build-host",
            "--sdk-zip",
            sdk,
            "--candidate",
            candidate,
            "--work-dir",
            directory,
        )
    print("Prepared isolated source inputs for", commit)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--output", type=Path, required=True)
    prepare(parser.parse_args().output)
