"""Check selected archives before running any code from them."""
import hashlib
import json
from pathlib import Path
import re
import stat
import zipfile


def require(condition, reason):
    if not condition:
        raise ValueError(reason)


def digest(path):
    with path.open("rb") as data:
        return hashlib.file_digest(data, "sha256").hexdigest()


def read(path):
    return json.loads(path.read_text(encoding="utf-8"))


def unpack(archive, root, dest):
    # A fresh directory with one known root also prevents old repository metadata shadowing the SDK.
    dest.mkdir()
    seen = set()
    with zipfile.ZipFile(archive) as bundle:
        for entry in bundle.infolist():
            name = entry.filename.rstrip("/")
            parts = name.split("/")
            require(parts[0] == root and not ({"", ".", ".."} & set(parts)) and "\\" not in name
                    and ":" not in name and not stat.S_ISLNK(entry.external_attr >> 16)
                    and name.casefold() not in seen, "Unexpected or duplicate ZIP path")
            seen.add(name.casefold())
            bundle.extract(entry, dest)
    return dest / root


def runtime_inputs(parser, *, required=True):
    parser.add_argument("--candidate", type=Path, required=required)
    parser.add_argument("--runtime-zip", type=Path, required=required)
    parser.add_argument("--runtime-sha256")
    parser.add_argument("--runtime-attempt", type=int)


def verified_runtime(args, target):
    candidate = read(args.candidate)
    version, commit = candidate["version"], candidate["gitCommit"]
    archive = candidate["archives"]["runtime"]
    require(re.fullmatch(r"[0-9]+[.][0-9]+[.][0-9]+", version) and re.fullmatch(r"[a-f0-9]{40}", commit),
            "Invalid Runtime candidate identity")
    sha = digest(args.runtime_zip)
    require(sha == archive["sha256"], "Runtime ZIP differs from candidate")
    identity = {"version": version, "gitCommit": commit, "archiveSha256": sha}
    if any(getattr(args, k, None) is not None for k in ("runtime_attempt", "runtime_sha256", "commit", "version")):
        require(args.runtime_attempt and args.runtime_attempt > 0 and args.runtime_sha256 == sha
                and args.commit == commit and args.version == version, "Different Runtime producer")
        identity["producerAttempt"] = args.runtime_attempt
    root = unpack(args.runtime_zip, f"xa-mass-server-runtime-{version}", target)
    manifest = read(root / "manifest.json")
    require(manifest["schemaVersion"] == 6 and manifest["version"] == version and manifest["gitCommit"] == commit
            and manifest["serverJar"] == f"lib/xa-mass-server-jvm-{version}.jar"
            and "consumer" in manifest["springProfiles"], "Runtime manifest mismatch")
    jar = root / manifest["serverJar"]
    require(digest(jar) == candidate["serverJarSha256"], "Server JAR differs from candidate")
    for name in ("frontend/dist/index.html", "examples/staging-ingress/staging_ingress/__main__.py",
                 "examples/consumer-business/batch-checks-configuration.json",
                 *(f"examples/{app}/{file}" for app in ("consumer-business", "xa-llm")
                   for file in ("runtime.yaml", "worker-groups.json"))):
        require((root / name).is_file(), "Missing deployment input " + name)
    identity["serverJarSha256"] = candidate["serverJarSha256"]
    return root, jar, identity
