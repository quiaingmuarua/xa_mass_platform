"""Install this Release's Java Host and loopback Providers on one Linux machine."""
import argparse
import hashlib
import json
import os
from pathlib import Path
import platform
import re
import socket
import subprocess
import tarfile
import tempfile
from urllib.parse import urlsplit

HERE = Path(__file__).resolve().parent.parent
OPT = Path("/opt/xa-mass-llm-worker")
ETC = Path("/etc/xa-mass-llm-worker")
SERVICE = "xa-mass-llm-worker.service"
USER = "xa-mass-llm"
STATUS = "/run/xa-mass-llm-worker/status.json"


def sha(path):
    h = hashlib.sha256()
    with path.open("rb") as stream:
        for block in iter(lambda: stream.read(1024 * 1024), b""):
            h.update(block)
    return h.hexdigest()


def command(*args):
    return subprocess.run(args, check=True)


def loaded_image(image, reference=None):
    """A containerd image index and a classic Docker image ID can name the same imported config."""
    reference = reference or image["tag"]
    item, = json.loads(subprocess.check_output(["docker", "image", "inspect", reference]))
    if (item["Os"], item["Architecture"]) != ("linux", "amd64"):
        raise ValueError("Loaded Provider is not linux/amd64")
    local = item["Id"]
    desc = item.get("Descriptor") or {}
    expected = {"application/vnd.oci.image.index.v1+json": image["indexDigest"],
                "application/vnd.oci.image.manifest.v1+json": image["manifestDigest"]}
    if local == image["configDigest"] or local == desc.get("digest") == expected.get(desc.get("mediaType")):
        return local
    # Some engines rewrite the index on import. Read the config actually attached to the local tag.
    with tempfile.TemporaryFile() as exported:
        subprocess.run(["docker", "image", "save", reference], stdout=exported, check=True)
        exported.seek(0)
        with tarfile.open(fileobj=exported, mode="r:") as image_tar:
            manifest, = json.load(image_tar.extractfile("manifest.json"))
            config = image_tar.getmember(manifest["Config"])
            if config.size > 8 * 1024 * 1024 or not config.isfile():
                raise ValueError("Invalid imported Provider config")
            actual = hashlib.sha256(image_tar.extractfile(config).read()).hexdigest()
            if "sha256:" + actual != image["configDigest"]:
                raise ValueError("Imported Provider config differs from the Release")
    return local


def put(path, data, mode=0o644, gid=-1):
    with tempfile.NamedTemporaryFile(dir=path.parent, delete=False) as f:
        tmp = Path(f.name)
        try:
            f.write(data); f.flush()
            os.fchmod(f.fileno(), mode)
            if gid != -1:
                os.fchown(f.fileno(), 0, gid)
            os.replace(tmp, path)
        finally:
            tmp.unlink(missing_ok=True)


def configuration(sample, existing, runtime, host_key, *, provider=False):
    if existing is not None:
        if (runtime and runtime != existing["runtimeApiBaseUrl"]) or (host_key and host_key != existing["hostKey"]):
            raise ValueError("Existing worker.json has a different identity or Runtime")
        return existing
    uri = urlsplit(runtime or "")
    if uri.scheme != "https" or not uri.hostname or uri.path not in ("","/") or uri.username or uri.password or uri.query or uri.fragment:
        raise ValueError("Supply --runtime with the trusted HTTPS Worker gateway on first install")
    config = dict(sample, hostKey=host_key or socket.gethostname().split(".")[0], runtimeApiBaseUrl=runtime,
                  statusFile=STATUS)
    if provider:
        config["providerAccessKeyFile"] = "provider.key"
    else:
        config["gatewayCredentialFile"] = "gateway.json"
    return config


def runtime_credential(config, *, first, basic_file=None, provider_file=None):
    basic = "gatewayCredentialFile" in config
    provider = "providerAccessKeyFile" in config
    if basic == provider or (basic and provider_file is not None) or (provider and basic_file is not None):
        raise ValueError("Cannot combine or switch Worker authentication modes")
    source = provider_file if provider else basic_file
    if first and source is None:
        raise ValueError("Supply a Provider key file or Basic gateway file on first install")
    name = config["providerAccessKeyFile" if provider else "gatewayCredentialFile"]
    if not isinstance(name, str) or not name or Path(name).name != name or name in (".", "..", "worker.json"):
        raise ValueError("Expected a private credential next to worker.json")
    target = ETC / name
    if target.is_symlink() or target.resolve() == (ETC / config["statusFile"]).resolve():
        raise ValueError("Unsafe Worker credential destination")
    source = source or target
    try:
        if not source.is_file() or source.stat().st_size > (134 if provider else 65536):
            raise ValueError()
        data = source.read_bytes()
        if provider:
            if not re.fullmatch(rb"xak_[a-zA-Z0-9_-]{8,128}(?:\r?\n)?", data):
                raise ValueError()
        else:
            fields = json.loads(data.decode("utf-8"))
            if (not isinstance(fields, dict) or set(fields) != {"keyId", "secret"}
                    or not all(isinstance(v, str) and v.strip() for v in fields.values())):
                raise ValueError()
    except (OSError, ValueError):
        raise ValueError("Invalid Worker credential file") from None
    return target, data


def reference_endpoint(config, instance):
    channel = instance.get("apiProvider")
    if channel is None:
        return instance["endpoint"]
    if "endpoint" in instance or channel not in config.get("apiProviders", {}):
        raise ValueError("Check the reference instance apiProvider")
    return config["apiProviders"][channel]["endpoint"]


def install(args):
    import grp
    if os.geteuid() != 0 or platform.machine() not in ("x86_64","amd64"):
        raise ValueError("Run as root on linux/amd64")
    raw = lambda p: json.loads(p.read_text(encoding="utf-8"))
    manifest = raw(HERE / "manifest.json")
    images = manifest["images"]
    for name, expected in manifest["sha256"].items():
        path = (HERE / name).resolve()
        if not path.is_relative_to(HERE) or sha(path) != expected:
            raise ValueError("Host Release payload failed checksum verification")
    assets = args.assets or HERE.parent
    for image in images.values():
        path = assets / image["asset"]
        if path.name != image["asset"] or sha(path) != image["sha256"]:
            raise ValueError("Provider Release archive failed checksum verification")
    java = subprocess.run(["/usr/bin/java","-version"], capture_output=True, text=True, check=True)
    if not re.search(r'version "21[."]', java.stderr + java.stdout):
        raise ValueError("Java 21 is required")
    command("docker","info","--format","{{.ServerVersion}}"); command("docker","compose","version")
    cfg_file = ETC / "worker.json"
    example = raw(HERE/"reference/worker.example.json")
    first = not cfg_file.exists()
    config = configuration(example, None if first else raw(cfg_file), args.runtime, args.host_key,
                           provider=args.provider_access_key_file is not None)
    cred, credential = runtime_credential(config, first=first, basic_file=args.gateway_credential_file,
                                          provider_file=args.provider_access_key_file)
    compose = raw(HERE/"reference/compose.json")
    for id_, service in compose["services"].items():
        p = config["providers"][id_]
        uri = urlsplit(reference_endpoint(config, p))
        if "model" in p:
            raise ValueError("Update worker.json before installation: replace each model with a singleton models array")
        if "protocol" in p or uri.path != "/v1/messages":
            raise ValueError("Update worker.json to native /v1/messages endpoints and remove protocol before installation")
        if (uri.scheme!="http" or uri.hostname!="127.0.0.1" or not uri.port
                or uri.query or uri.fragment or type(p["maxParallel"]) is not int or p["maxParallel"]<=0
                or p.get("models")!=example["providers"][id_]["models"]):
            raise ValueError("Invalid reference Provider coordinates")
        service["ports"]=[f"127.0.0.1:{uri.port}:8080"]
        service["environment"]["LLAMA_ARG_N_PARALLEL"]=str(p["maxParallel"])
    for image in images.values():
        command("docker","load","--input",str(assets/image["asset"]))
        loaded_image(image)
    if subprocess.run(["id","-u",USER],capture_output=True).returncode:
        command("useradd","--system","--user-group","--no-create-home","--shell","/usr/sbin/nologin",USER)
    gid = grp.getgrnam(USER).gr_gid
    OPT.mkdir(mode=0o755,parents=True,exist_ok=True); ETC.mkdir(mode=0o750,parents=True,exist_ok=True)
    os.chown(ETC,0,gid); os.chmod(ETC,0o750)
    if first:
        put(cfg_file,(json.dumps(config,indent=2)+"\n").encode(),0o640,gid)
    put(cred,credential,0o640,gid)
    put(OPT/"llm-worker.jar",(HERE/"llm-worker.jar").read_bytes())
    put(OPT/"compose.json",(json.dumps(compose,indent=2)+"\n").encode())
    put(OPT/"manifest.json",(HERE/"manifest.json").read_bytes())
    put(Path("/etc/systemd/system")/SERVICE,(HERE/"systemd"/SERVICE).read_bytes())
    command("docker","compose","-p","xa-mass-llm","-f",str(OPT/"compose.json"),"up","-d","--no-build","--pull","never")
    command("systemctl","daemon-reload"); command("systemctl","enable",SERVICE); command("systemctl","restart",SERVICE)
    print("Started",SERVICE,"from Release",manifest["version"],"using",cfg_file)


if __name__=="__main__":
    parser=argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--runtime",help="Trusted HTTPS Worker gateway (first install)")
    parser.add_argument("--host-key",help="Stable registration prefix (defaults to this machine's hostname)")
    identity = parser.add_mutually_exclusive_group()
    identity.add_argument("--gateway-credential-file",type=Path,help="Private Basic gateway JSON")
    identity.add_argument("--provider-access-key-file",type=Path,help="Private file containing one Provider access key")
    parser.add_argument("--assets",type=Path,help="Directory of the two Release image archives (defaults to the ZIP's parent)")
    install(parser.parse_args())
