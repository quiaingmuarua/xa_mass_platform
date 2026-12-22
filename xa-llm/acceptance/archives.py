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


def local_receipt(archive, path):
    """Record a locally built ZIP. Compare its checkout identity separately in Nightly."""
    with zipfile.ZipFile(archive) as z:
        manifest = json.loads(z.read(next(n for n in z.namelist() if n.endswith("/manifest.json") and n.count("/") == 1)))
        prefix = "xa-mass-server-runtime-" + manifest["version"] + "/"
        with z.open(prefix + manifest["serverJar"]) as jar:
            server = hashlib.file_digest(jar, "sha256").hexdigest()
    path.write_text(json.dumps(dict(version=manifest["version"], gitCommit=manifest["gitCommit"],
                                    archives=dict(runtime=dict(sha256=digest(archive))), serverJarSha256=server)))
    return path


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


class Platform:
    VERSION = "4.23.0"
    COMMIT = "e0f09222af8ee998baaaf34373a915bb8558ce5a"
    RUNTIME_JAR = "160dc16df5f0b551cd0b0fb2f20c2c477d48e2b0ccbc4ed4b6459ac28fc21a7e"
    ZIP_SHA = {"server-runtime": "03bf78b5900f06ef1a95ee095916fbdd7da3e033387058c364d13ddf55a720b5",
               "worker-sdk": "904ae330b87c30f65ff7e2642664ec30397b9bcb5ac16d809ed878e708d5e52c"}


def release_inputs(directory, work, evidence, *, host, platform):
    pins = {**platform.ZIP_SHA, "llm-worker-host": host.ZIP_SHA["llm-worker-host"]}
    for component, expected in pins.items():
        product = host if component == "llm-worker-host" else platform
        name = f"xa-mass-{component}-{product.VERSION}"
        archive = directory / (name + ".zip")
        require(digest(archive) == expected and
              (directory / (name + ".zip.sha256")).read_text().strip() == expected + "  " + archive.name,
              "Unverified release file")
        root = unpack(archive, name, work / component)
        meta = read(root / "manifest.json")
        require((meta["version"], meta["gitCommit"]) == (product.VERSION, product.COMMIT), "Unverified manifest")
        if component == "server-runtime":
            jar = root / meta["serverJar"]
            require(meta["schemaVersion"] == 6 and digest(jar) == platform.RUNTIME_JAR, "Server JAR differs")
            runtime = root, jar, dict(version=platform.VERSION, gitCommit=platform.COMMIT,
                                      archiveSha256=expected, serverJarSha256=platform.RUNTIME_JAR)
        elif component == "worker-sdk":
            gateway = root / "examples/independent-runtime"
            require(meta["schemaVersion"] == 2 and (gateway / "staging_ingress/gateway.py").is_file(), "SDK fixture")
        else:
            require(meta["schemaVersion"] == 2 and
                  digest(root / "llm-worker.jar") == meta["sha256"]["llm-worker.jar"] == host.HOST_JAR,
                  "Host JAR differs")
            kit = archive
    evidence.update(release=platform.VERSION, commit=platform.COMMIT, archives=pins, hostJarSha256=host.HOST_JAR,
                    serverJarSha256=platform.RUNTIME_JAR)
    return runtime, gateway, kit
