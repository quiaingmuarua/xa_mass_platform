"""Resolve the single approved previous immutable Runtime and standalone Host."""

from __future__ import annotations

import argparse
import json
from pathlib import Path
import subprocess
import sys
import zipfile

from run_independent_runtime import github, resolve_release, sha256

sys.path.insert(0, str(Path(__file__).resolve().parents[2]))
from distribution.release_metadata import metadata


def baseline(repo, tag):
    lock = resolve_release(repo, tag)
    runtime = f"xa-mass-server-runtime-{tag[1:]}.zip"
    return {
        "version": tag[1:],
        "commit": lock["commit"],
        "sha256": lock["assets"][runtime]["sha256"],
        "releaseId": lock["releaseId"],
    }


def stage(repo, output, tag):
    source = baseline(repo, tag)
    output.mkdir(parents=True, exist_ok=True)
    # Use the previous Host, rather than upgrading supply behind the deployer's back.
    release = github(f"repos/{repo}/releases/{source['releaseId']}")
    assets = {a["name"]: a for a in release["assets"]}
    for component in ("server-runtime", "llm-worker-host"):
        name = f"xa-mass-{component}-{source['version']}.zip"
        for path in (name, name + ".sha256"):
            asset = assets[path]
            target = output / path
            with target.open("xb") as stream:
                subprocess.run(
                    [
                        "gh",
                        "api",
                        "-H",
                        "Accept: application/octet-stream",
                        f"repos/{repo}/releases/assets/{int(asset['id'])}",
                    ],
                    stdout=stream,
                    check=True,
                )
            if asset["state"] != "uploaded" or asset["digest"] != "sha256:" + sha256(target):
                raise ValueError("Previous release asset mismatch")
        archive = output / name
        if (output / (name + ".sha256")).read_text().split() != [sha256(archive), name]:
            raise ValueError("Previous release checksum mismatch")
        with zipfile.ZipFile(archive) as z:
            (manifest,) = [p for p in z.namelist() if p.endswith("/manifest.json") and p.count("/") == 1]
            info = json.loads(z.read(manifest))
            if info["version"] != source["version"] or info["gitCommit"] != source["commit"]:
                raise ValueError("Previous package commit or version mismatch")
            if component == "llm-worker-host":
                jar = output / "llm-worker.jar"
                jar.write_bytes(z.read(manifest.removesuffix("manifest.json") + "llm-worker.jar"))
                if sha256(jar) != info["sha256"]["llm-worker.jar"]:
                    raise ValueError("Previous Host JAR mismatch")
            elif sha256(archive) != source["sha256"]:
                raise ValueError("Runtime changed during acquisition")
    (output / "source.json").write_text(json.dumps(source) + "\n")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--repository", required=True)
    parser.add_argument("--output", type=Path, required=True)
    parser.add_argument("--from-tag", default=metadata()["upgradeFrom"])
    opts = parser.parse_args()
    stage(opts.repository, opts.output, opts.from_tag)
