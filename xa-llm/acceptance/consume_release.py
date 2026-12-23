"""Exercise only the exported release archives on a fresh CPU runner."""
import argparse
import json
from pathlib import Path
import secrets
import subprocess
import sys
import tempfile
import zipfile

ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0,str(ROOT / "xa-llm/worker-host/packaging"))
import chat_host_release as kit
from archives import runtime_inputs, unpack, verified_runtime
from run_provider_proof import ReferenceChat, await_ready, live_cases, create_user
from fixture_channels import approve_file, release_session
from gateway_process import run_gateway
from shared_capacity import A, B, C, exercise_capacity
import anthropic


def installed_proof(a, installed, manifest):
    """Run the documented single-machine install on a disposable Ubuntu Actions VM."""
    service = "xa-mass-llm-worker.service"
    unit = Path("/etc/systemd/system") / service
    cfg = Path("/etc/xa-mass-llm-worker")
    dropin = unit.with_name(service + ".d")
    admin = lambda *args: subprocess.run(["sudo", "-n", *map(str, args)], check=True)
    marker = "release-chat-" + secrets.token_hex(12)
    proof = {"passed": False, "redis": {}, "providers": {}, "stage": "install"}
    out = a.output / "dual"
    try:
        kit.need(not unit.exists() and not cfg.exists() and not dropin.exists() and
                 not Path("/opt/xa-mass-llm-worker").exists(), "Installation proof requires a clean machine")
        with tempfile.TemporaryDirectory(prefix="chat-release-install-") as tmp:
            work = Path(tmp)
            proof["stage"] = "verify-runtime"
            runtime = verified_runtime(a, work / "runtime")
            with release_session(
                    a, work, {"input": marker}, proof, runtime, reference=True) as (module, run, gate, supplier, _):
                proof["stage"] = "install"
                trust = work / "trust.p12"
                subprocess.run(["keytool","-importcert","-noprompt","-alias","fixture","-file",str(gate.ca_file),
                                "-keystore",str(trust),"-storepass","changeit"],check=True,capture_output=True)
                admin("install","-d","-m","755",dropin)
                admin("install","-m","644",trust,dropin/"trust.p12")
                env=work/"tls.conf"
                env.write_text(f'[Service]\nEnvironment="JAVA_TOOL_OPTIONS=-Djavax.net.ssl.trustStore={dropin}/trust.p12 -Djavax.net.ssl.trustStorePassword=changeit"\n')
                admin("install","-m","644",env,dropin/"tls.conf")
                credential=work/"provider.key"; credential.write_text(supplier + "\n", encoding="utf-8")
                credential.chmod(0o600)
                try:
                    admin("/usr/bin/python3",installed/"reference/install.py","--assets",a.assets.resolve(),"--runtime",gate.worker_url,
                          "--host-key","standalone-release","--provider-access-key-file",credential)
                    def private_read(path):
                        return subprocess.check_output(["sudo", "-n", "cat", path])
                    saved = private_read(cfg / "worker.json")
                    config = json.loads(saved)
                    kit.need(config.get("providerAccessKeyFile") == "provider.key" and
                             supplier.encode() not in saved and "gatewayCredentialFile" not in config,
                             "Installer did not isolate the Provider key")
                    mode = subprocess.check_output(["sudo", "-n", "stat", "-c", "%a:%U:%G", cfg / "provider.key"],
                                                   text=True).strip()
                    kit.need(mode == "640:root:xa-mass-llm" and private_read(cfg / "provider.key") == credential.read_bytes(),
                             "Installed Provider credential or permissions differ")
                    proof["hostJarSha256"]=kit.file_hash(Path("/opt/xa-mass-llm-worker/llm-worker.jar"))
                    kit.need(proof["hostJarSha256"]==manifest["sha256"]["llm-worker.jar"], "Installer changed Host bytes")
                    approve_file(module, run, "provider", ["sudo", "-n", "/usr/bin/java", "-jar",
                        "/opt/xa-mass-llm-worker/llm-worker.jar", "--config", cfg / "worker.json"], work)
                    admin("systemctl", "enable", "--now", service)
                    roots,containers={},{}
                    for k,(model,port,_) in kit.MODELS.items():
                        base=roots[model]=f"http://127.0.0.1:{port}"
                        await_ready(base)
                        cid=subprocess.check_output(["docker","compose","-p","xa-mass-llm","-f","/opt/xa-mass-llm-worker/compose.json",
                                                     "ps","-q",k],text=True).strip()
                        container, = json.loads(subprocess.check_output(["docker","inspect",cid]))
                        im=manifest["images"][k]
                        kit.need(container["Config"]["Image"]==im["tag"],"Wrong Provider reference on running container")
                        image=kit.loaded(im, container["Image"])
                        proof["providers"][model]={"imageId":image};containers[model]=cid
                    def connected():
                        status = subprocess.run(["sudo","-n","cat","/run/xa-mass-llm-worker/status.json"],capture_output=True)
                        if status.returncode:
                            return False
                        snapshot=json.loads(status.stdout)
                        kit.need(snapshot.get("authenticationMode") == "provider" and supplier.encode() not in status.stdout,
                                 "Installed Host did not use private Provider authentication")
                        names={"provider-a":("alpha","beta"),"provider-b":("gamma",)}
                        ids={names[r["provider"]][r["ordinal"]-1]:r["workerId"] for r in snapshot["replicas"]
                             if r["state"]=="socket_open" and r["workerId"]}
                        if len(set(ids.values()))==3 and run.network_connected(list(ids.values())):
                            run.chat_workers=ids
                            return True
                    run.wait_for(connected,60,"installed Host's three verified connections")
                    proof["authenticationMode"] = "provider"
                    chat=ReferenceChat(module,run)
                    proof["modelByWorkerId"]=chat.await_properties()
                    live_cases(chat,roots,containers,marker,proof)
                finally:
                    if unit.exists():
                        admin("systemctl","disable","--now",service)
                    compose=Path("/opt/xa-mass-llm-worker/compose.json")
                    if compose.is_file(): admin("docker","compose","-p","xa-mass-llm","-f",compose,"down")
                    if cfg.exists(): admin("rm","-f",cfg/"provider.key")
        proof.update(passed=True,stage="complete")
    finally:
        (out/"summary.json").write_bytes(kit.encoded(proof)+b"\n")
    return proof


def install_cli(archive, expected, work):
    kit.need(archive is not None and kit.file_hash(archive) == expected, "Java CLI differs from producer")
    launcher = unpack(archive, "xa-llm-check", work / "cli") / "bin/xa-llm-check"
    launcher.chmod(0o700)
    return launcher


def consume(a):
    standalone = a.phase == "standalone"
    a.output.mkdir(parents=True, exist_ok=not standalone)
    diagnostics = a.output / "dual"
    diagnostics.mkdir(exist_ok=not standalone)

    def stage(name):
        (diagnostics / "summary.json").write_bytes(kit.encoded({"passed": False, "stage": name}) + b"\n")

    stage("verify-release-assets")
    archive = a.assets / kit.host_name(a.version)
    archive_hash = kit.file_hash(archive)
    kit.need(archive.with_name(archive.name + ".sha256").read_text().strip() ==
             f"{archive_hash}  {archive.name}", "Host sidecar differs")
    m=kit.inspect_kit(archive,a.version,a.commit)
    source=json.loads(a.receipt.read_text())
    kit.need(source["passed"] and source["gitCommit"]==a.commit and
             (source["producerAttempt"],source["archiveSha256"])==(m["proof"]["previewAttempt"],m["proof"]["previewSha256"])
             and (a.run_id,a.producer_attempt)==(m["proof"]["runId"],m["proof"]["producerAttempt"]), "Preview or Producer differs")
    installed = a.output / archive.stem
    if standalone:
        with zipfile.ZipFile(archive) as z:
            z.extractall(a.output)
    for n, expected in m["sha256"].items():
        kit.need(kit.file_hash(installed / n) == expected, "Host kit changed between phases")
    for n, target in (("llm-worker.jar", "llm-worker.jar"), ("worker.example.json", "reference/worker.example.json")):
        kit.need(kit.file_hash(a.preview_root / "chat-worker" / n) == m["sha256"][target],
                 "Host and consumed Preview bytes differ")
    evidence = a.output / "standalone.json"
    identity = dict(archiveSha256=archive_hash, jarSha256=m["sha256"]["llm-worker.jar"], proof=m["proof"],
                    gatewayCliSha256=a.gateway_cli_sha256, anthropicSdk=anthropic.__version__,
                    gitCommit=a.commit, version=a.version)
    if standalone:
        kit.need(not any((a.assets / im["asset"]).exists() for im in m["images"].values()),
                 "Standalone phase must precede image download")
        proof = dict(identity, gatewayOnly={"redis": {}})
        a.candidate_host = installed
        with tempfile.TemporaryDirectory(prefix="independent-host-") as tmp:
            work = Path(tmp).resolve()
            runtime = verified_runtime(a, work / "runtime")
            stage("verify-java-cli")
            launcher = install_cli(a.gateway_cli, a.gateway_cli_sha256, work)
            inputs = argparse.Namespace(**vars(a))
            inputs.gateway_cli = launcher
            stage("java-gateway")
            gateway = proof["gatewayOnly"]
            try:
                run_gateway(inputs, work / "gateway", gateway, runtime, create_user)
                kit.verify_gateway_receipt(gateway)
            except Exception:
                # Only the locally controlled stage/category may leave the private working directory.
                summary = dict(passed=False, stage="java-gateway", gatewayStage=gateway.get("stage"),
                               failure=gateway.get("failure", "incomplete"))
                (diagnostics / "summary.json").write_bytes(kit.encoded(summary) + b"\n")
                raise
            stage("shared-capacity")
            shared = proof["sharedCapacity"] = {"redis": {}}
            home = work / "shared"
            home.mkdir()
            markers = {name: secrets.token_hex(24) for name in ("input", "left", "right")}
            options = argparse.Namespace(**vars(a), model_targets=[(A, 2), (B, 3), (C, 1)])
            with release_session(options, home, markers, shared, runtime) as (api, run, gate, supplier, _):
                exercise_capacity(installed, home, run, api, gate, supplier, markers, shared)
            shared.update(stage="complete", passed=True)
        kit.need(proof["gatewayOnly"]["hostJarSha256"] == identity["jarSha256"] and
                 proof["sharedCapacity"]["offlineCheck"] and proof["sharedCapacity"]["sourcesVerified"],
                 "Missing independent Host evidence")
        proof.update(passed=True, stage="complete")
        evidence.write_bytes(kit.encoded(proof) + b"\n")
        return
    stage("verify-standalone")
    independent = json.loads(evidence.read_text())
    kit.verify_gateway_receipt(independent.get("gatewayOnly", {}))
    kit.need(independent["passed"] and all(independent[k] == v for k, v in identity.items()),
             "Standalone consumer used another Host")
    stage("verify-images")
    hashes = {archive.name: archive_hash}
    for key,im in m["images"].items():
        path=a.assets/im["asset"]
        kit.verify_image(path,im)
        kit.need(path.with_name(path.name + ".sha256").read_text().strip() ==
                 f"{im['sha256']}  {path.name}", "Provider sidecar differs")
        kit.need(subprocess.run(["docker","image","inspect",im["tag"]],capture_output=True).returncode!=0,
                 "Release proof must load into a fresh store")
        hashes[path.name]=im["sha256"]
    proof=installed_proof(a,installed,m)
    kit.need(proof["runtime"] == independent["gatewayOnly"]["runtime"] == independent["sharedCapacity"]["runtime"],
             "Runtime differs across independent and reference phases")
    kit.need(proof["runtime"]["producerAttempt"] == source["hostBuild"]["sdkProducerAttempt"],
             "Runtime and SDK came from different candidate producers")
    ids={k:proof["providers"][model]["imageId"] for k,(model,_,_) in kit.MODELS.items()}
    result=dict(passed=True,gitCommit=a.commit,version=a.version,files=hashes,proof=m["proof"],
                standaloneSha256=kit.file_hash(evidence),
                jarSha256=proof["hostJarSha256"],images=ids,hostBuild=source["hostBuild"],
                runtime=proof["runtime"],anthropicSdk=anthropic.__version__)
    (a.output/"release-proof.json").write_bytes(kit.encoded(result)+b"\n")


if __name__=="__main__":
    p=argparse.ArgumentParser(description=__doc__)
    runtime_inputs(p)
    p.add_argument("--phase",choices=("standalone","reference"),required=True)
    p.add_argument("--gateway-cli", type=Path, help="Exercised Java CLI ZIP for standalone consumption")
    p.add_argument("--gateway-cli-sha256", required=True)
    for k in ("assets","output","preview-root","receipt","gateway-fixture"):p.add_argument("--"+k,type=Path,required=True)
    for k in ("version","commit"):p.add_argument("--"+k,required=True)
    for k in ("producer-attempt","run-id"):p.add_argument("--"+k,type=int,required=True)
    consume(p.parse_args())
