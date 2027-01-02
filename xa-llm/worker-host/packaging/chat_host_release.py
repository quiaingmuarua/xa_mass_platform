"""Build and verify the immutable standalone Host and its two single-platform image archives."""
from __future__ import annotations

import argparse
import gzip
import hashlib
import io
import json
from pathlib import Path
import re
import shutil
import subprocess
import tarfile
import tempfile
import zipfile

from chat_host_assets.reference.install import loaded_image as loaded

MODELS = {"provider-a": ("qwen3-0.6b", 8080, 2), "provider-b": ("qwen3-1.7b", 8081, 1)}
OCI = "application/vnd.oci.image."
LIMIT = 2 ** 31
FILES = {"llm-worker.jar", "worker.example.json", "README.md", "systemd/xa-mass-llm-worker.service",
         "reference/worker.example.json", "reference/compose.json", "reference/README.md", "reference/install.py"}


def need(ok, message):
    if not ok:
        raise ValueError(message)


def encoded(value):
    return json.dumps(value, sort_keys=True, separators=(",", ":")).encode()


def digest(stream):
    h = hashlib.sha256()
    for chunk in iter(lambda: stream.read(1024 * 1024), b""):
        h.update(chunk)
    return h.hexdigest()


def file_hash(path):
    with path.open("rb") as stream:
        return digest(stream)


def verify_gateway_receipt(gateway):
    """Check the Java consumer receipt at both handoff and promotion."""
    messages = gateway.get("messages", {})
    responses = gateway.get("responses", {})
    need(responses.get("earlyText") is True and responses.get("sameKeyAndWorkers") is True and responses.get("verified") is True
         and responses.get("usageRows") == 1 and responses.get("upstreamCalls") == 1,
         "Incomplete shared Worker Responses receipt")
    need(gateway.get("passed") is True and gateway.get("stage") == "complete"
         and gateway.get("personalDiscovery") is True and gateway.get("platformInferenceDenied") is True
         and gateway.get("cleanup") is True and messages.get("stage") == "complete"
         and messages.get("deployment") == "independent" and messages.get("sdkLanguage") == "java"
         and messages.get("sdk") == "3.25.0" and messages.get("upstreamCalls") == 9
         and messages.get("usageRows") == 10 and all(messages.get(k) is True for k in (
             "toolRoundTrip", "thinkingRoundTrip", "nativeExtension", "cacheUsage", "statelessHistory",
             "cancelAndReuse", "incompleteRejected", "nativeSessionForwarded")),
         "Incomplete independent Java Messages receipt")


def host_name(version):
    return f"xa-mass-llm-worker-host-{version}.zip"


def image_name(version, model):
    return f"xa-mass-chat-provider-{model}-linux-amd64-{version}.tar.gz"


def tag(version, model):
    return f"xa-mass/chat-provider:{version}-{model}"


def coords(version, commit):
    need(isinstance(version, str) and re.fullmatch(r"[0-9]+\.[0-9]+\.[0-9]+", version)
         and isinstance(commit, str) and re.fullmatch(r"[0-9a-f]{40}", commit), "Invalid release coordinates")


def descriptor(media, fingerprint, size):
    return {"mediaType": OCI + media, "digest": "sha256:" + fingerprint, "size": size}


def content_desc(media, data):
    return descriptor(media, hashlib.sha256(data).hexdigest(), len(data))


def blob(desc):
    return "blobs/sha256/" + desc["digest"].removeprefix("sha256:")


def add(tar, name, data, size=None):
    info = tarfile.TarInfo(name)
    info.size = len(data) if size is None else size
    tar.addfile(info, io.BytesIO(data) if size is None else data)


def export_image(raw, out, ref):
    # Normalize docker-save's classic or containerd layout to one platform.
    # Both OCI readers and classic docker load consume these same content blobs.
    with tarfile.open(raw, "r:") as src:
        legacy, = json.load(src.extractfile("manifest.json"))
        conf = src.extractfile(legacy["Config"]).read()
        cfg = json.loads(conf)
        need((cfg["os"], cfg["architecture"]) == ("linux", "amd64"), "Expected linux/amd64 image")
        config = content_desc("config.v1+json", conf)
        layers = []
        for name in legacy["Layers"]:
            with src.extractfile(name) as stream:
                magic = stream.read(4)
                stream.seek(0)
                codec = "+gzip" if magic.startswith(b"\x1f\x8b") else "+zstd" if magic == b"\x28\xb5\x2f\xfd" else ""
                layers.append(descriptor("layer.v1.tar" + codec, digest(stream), src.getmember(name).size))
        manifest = encoded({"schemaVersion": 2, "mediaType": OCI + "manifest.v1+json", "config": config, "layers": layers})
        desc = content_desc("manifest.v1+json", manifest)
        index = encoded({"schemaVersion": 2, "mediaType": OCI + "index.v1+json", "manifests": [
            dict(desc, platform={"os": "linux", "architecture": "amd64"}, annotations={
                "io.containerd.image.name": "docker.io/" + ref, "org.opencontainers.image.ref.name": ref})]})
        compatible = encoded([{"Config": blob(config), "RepoTags": [ref], "Layers": list(map(blob, layers))}])
        with out.open("xb") as dest, gzip.GzipFile(fileobj=dest, mode="wb", compresslevel=1, mtime=0) as gz, tarfile.open(fileobj=gz, mode="w|") as tar:
            for name, data in (("oci-layout", b'{"imageLayoutVersion":"1.0.0"}'), ("index.json", index),
                               ("manifest.json", compatible), (blob(desc), manifest), (blob(config), conf)):
                add(tar, name, data)
            written = set()
            for path, layer in zip(legacy["Layers"], layers, strict=True):
                if blob(layer) not in written:
                    with src.extractfile(path) as stream:
                        add(tar, blob(layer), stream, layer["size"])
                    written.add(blob(layer))
    need(out.stat().st_size < LIMIT, "Provider archive exceeds the Release asset limit")
    return {"asset": out.name, "sha256": file_hash(out), "platform": "linux/amd64", "tag": ref,
            "indexDigest": "sha256:" + hashlib.sha256(index).hexdigest(),
            "manifestDigest": desc["digest"], "configDigest": config["digest"]}


def verify_image(path, image):
    need(path.is_file() and not path.is_symlink() and path.stat().st_size < LIMIT and file_hash(path) == image["sha256"],
         "Provider archive fingerprint differs")
    metadata = {"oci-layout", "index.json", "manifest.json"}
    man, cfg = ("blobs/sha256/" + image[k].removeprefix("sha256:") for k in ("manifestDigest", "configDigest"))
    seen, small = {}, {}
    with tarfile.open(path, "r|gz") as tar:
        for entry in tar:
            need(entry.isfile() and entry.name not in seen and (entry.name in metadata or re.fullmatch(
                r"blobs/sha256/[a-f0-9]{64}", entry.name)), "Unexpected image archive member")
            stream = tar.extractfile(entry)
            if entry.name in metadata | {man, cfg}:
                need(entry.size < 8 * 1024 * 1024, "Image metadata is too large")
                data = stream.read()
                small[entry.name] = json.loads(data)
                actual = hashlib.sha256(data).hexdigest()
            else:
                actual = digest(stream)
            seen[entry.name] = (actual, entry.size)
            if entry.name not in metadata:
                need(entry.name.endswith("/" + actual), "Image blob digest differs")
    idx, = small["index.json"]["manifests"]
    manifest = small[man]
    entries = [idx, manifest["config"], *manifest["layers"]]
    need(set(seen) == metadata | {blob(d) for d in entries} and all(seen[blob(d)][1] == d["size"] for d in entries)
         and "sha256:" + seen["index.json"][0] == image["indexDigest"] and idx["digest"] == image["manifestDigest"]
         and manifest["config"]["digest"] == image["configDigest"] and small[cfg]["os"] == "linux"
         and small[cfg]["architecture"] == "amd64" and small["manifest.json"] == [
             {"Config": cfg, "RepoTags": [image["tag"]], "Layers": list(map(blob, manifest["layers"]))}],
         "Image platform, tag or descriptor chain differs")


def compose(version, providers):
    services = {}
    for key, (model, port, slots) in MODELS.items():
        p = providers[key]
        need(p.get("models") == [model] and p["endpoint"] == f"http://127.0.0.1:{port}/v1/messages"
             and type(p["maxParallel"]) is int and p["maxParallel"] == slots, "Unexpected reference topology")
        services[key] = {"image": tag(version, model), "pull_policy": "never", "restart": "unless-stopped",
                         "ports": [f"127.0.0.1:{port}:8080"], "environment": {"LLAMA_ARG_N_PARALLEL": str(p["maxParallel"])}}
    need(set(providers) == set(services), "Unexpected Provider identifiers")
    return {"services": services}


def inspect_kit(path, version, commit):
    coords(version, commit)
    root = host_name(version).removesuffix(".zip") + "/"
    with zipfile.ZipFile(path) as z:
        expected = {root + n for n in FILES | {"manifest.json"}}
        need(set(z.namelist()) == expected and len(z.infolist()) == len(expected)
             and all(i.file_size < 64 * 1024 * 1024 and i.external_attr >> 28 != 10 for i in z.infolist()), "Unexpected Host ZIP contents")
        m = json.loads(z.read(root + "manifest.json"))
        need(m["schemaVersion"] == 2 and (m["version"], m["gitCommit"]) == (version, commit)
             and m["sha256"] == {n: hashlib.sha256(z.read(root + n)).hexdigest() for n in FILES}, "Host payload identity differs")
        need(set(m["images"]) == set(MODELS) and all(
            (im["asset"], im["tag"], im["platform"]) == (image_name(version, MODELS[k][0]), tag(version, MODELS[k][0]), "linux/amd64")
            and re.fullmatch(r"[a-f0-9]{64}", im["sha256"]) and all(re.fullmatch(r"sha256:[a-f0-9]{64}", im[f])
                for f in ("manifestDigest", "configDigest", "indexDigest")) for k, im in m["images"].items()), "Invalid Provider manifest")
        proof = m["proof"]
        need(all(type(proof.get(k)) is int and proof[k] > 0 for k in ("runId", "producerAttempt", "previewAttempt"))
             and re.fullmatch(r"[a-f0-9]{64}", proof["previewSha256"]), "Invalid Host Proof coordinates")
        example = json.loads(z.read(root + "worker.example.json"))
        need(set(example) == {"hostKey","statusFile","runtimeApiBaseUrl","providerAccessKeyFile","providers",
                              "apiProviders","requireQualifiedChannels"}
             and example["providerAccessKeyFile"] == "./credentials/runtime.key"
             and example["requireQualifiedChannels"] is True
             and set(example["apiProviders"]) == {"gateway"}
             and example["providers"] and all(
                 set(p) == {"models","apiProvider","apiKeyFile","maxParallel"}
                 and p["apiKeyFile"] == "./credentials/upstream.key" and p["apiProvider"]=="gateway"
                 and len(p["models"]) > 1 and example["apiProviders"]["gateway"] == dict(
                     definitionId="example-gateway",definitionRevision=1,
                     endpoint="https://provider.example.com/v1/messages", authentication="bearer",
                     modelMapping={m:m for m in p["models"]})
                 for p in example["providers"].values()), "Unexpected standalone Host example")
        sample = json.loads(z.read(root + "reference/worker.example.json"))
        need(set(sample) == {"hostKey","statusFile","providers","runtimeApiBaseUrl"}
             and all(set(p) == {"models","endpoint","maxParallel","awaitHealth"} and p["awaitHealth"] is True for p in sample["providers"].values())
             and json.loads(z.read(root + "reference/compose.json")) == compose(version, sample["providers"]), "Invalid public Host example or Compose")
    return m


def build(a):
    coords(a.version, a.commit)
    candidate = json.loads((a.candidate / "manifest.json").read_text())
    need(candidate["gitCommit"] == a.commit and candidate["producerAttempt"] > 0, "Wrong candidate Preview")
    files = {n: (a.candidate / n).read_bytes() for n in ("llm-worker.jar", "worker.example.json")}
    need(candidate["sha256"] == {n: hashlib.sha256(b).hexdigest() for n, b in files.items()}, "Rebuilt or changed candidate")
    here = Path(__file__).resolve().parent
    files["reference/worker.example.json"] = files.pop("worker.example.json")
    files["reference/compose.json"] = encoded(compose(a.version, json.loads(files["reference/worker.example.json"])["providers"]))
    for n in FILES - files.keys():
        src = here / "chat_host_assets" / n
        files[n] = src.read_bytes()
    a.output.mkdir(parents=True, exist_ok=False)
    images = {}
    for (key, (model, _, _)), source in zip(MODELS.items(), (a.image_small, a.image_large), strict=True):
        with tempfile.TemporaryDirectory() as tmp:
            raw = Path(tmp) / "image.tar"
            subprocess.run(["docker","image","save","--output",str(raw),source], check=True)
            images[key] = export_image(raw, a.output / image_name(a.version, model), tag(a.version, model))
    manifest = {"schemaVersion":2, "version":a.version, "gitCommit":a.commit, "images":images,
                "sha256":{n:hashlib.sha256(b).hexdigest() for n,b in files.items()},
                "proof":{"runId":a.run_id,"producerAttempt":a.attempt,"previewAttempt":candidate["producerAttempt"],
                         "previewSha256":candidate["previewSha256"]}}
    dest = a.output / host_name(a.version)
    with zipfile.ZipFile(dest, "x", compression=zipfile.ZIP_DEFLATED) as z:
        for n,b in {**files,"manifest.json":encoded(manifest)}.items():
            z.writestr(dest.stem + "/" + n,b)
    inspect_kit(dest,a.version,a.commit)
    for p in sorted(a.output.iterdir()):
        p.with_name(p.name + ".sha256").write_text(f"{file_hash(p)}  {p.name}\n", encoding="ascii")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    for k in ("candidate","output"):
        parser.add_argument("--"+k,type=Path,required=True)
    for k in ("version","commit","image-small","image-large"):
        parser.add_argument("--"+k,required=True)
    for k in ("run-id","attempt"):
        parser.add_argument("--"+k,type=int,required=True)
    build(parser.parse_args())
