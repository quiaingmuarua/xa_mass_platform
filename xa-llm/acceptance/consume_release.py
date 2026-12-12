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
from candidate_host import worker_gateway
from preview_runtime import independent_ports, preview
from redis_witness import RedisWitness, isolated_redis
from run_provider_proof import ReferenceChat, await_ready, live_cases, prepare_consumers, prepare_supplier
from client_install import installed_client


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
            with installed_client(a.client_wheel, proof), isolated_redis(work, "redis:7.4.10") as (redis, url), RedisWitness(redis, {
                    "input": marker}, proof["redis"]) as monitor, worker_gateway(
                    work, independent_ports(), a.gateway_fixture) as gate, preview(
                    a.root.resolve(), work, url, gateway=gate, client_proof=True) as (module, run):
                kit.need(set(run.processes) == {"server"}, "Unexpected Preview-managed Worker")
                prepare_consumers(module, run, monitor)
                supplier = prepare_supplier(module, run, monitor)
                proof["serverSha256"] = run.artifacts["server"]["sha256"]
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
                    admin("/usr/bin/python3",installed/"install.py","--assets",a.assets.resolve(),"--runtime",gate.worker_url,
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


def consume(a):
    a.output.mkdir(parents=True, exist_ok=False)
    diagnostics = a.output / "dual"
    diagnostics.mkdir()
    # Input checks may fail before the installer can record its own stage.
    (diagnostics / "summary.json").write_bytes(kit.encoded({"passed": False, "stage": "verify-release-assets"}) + b"\n")
    archive=a.assets/kit.host_name(a.version)
    m=kit.inspect_kit(archive,a.version,a.commit)
    source=json.loads(a.receipt.read_text())
    kit.need(source["passed"] and source["gitCommit"]==a.commit and
             (source["producerAttempt"],source["archiveSha256"])==(m["proof"]["previewAttempt"],m["proof"]["previewSha256"])
             and (a.run_id,a.producer_attempt)==(m["proof"]["runId"],m["proof"]["producerAttempt"]), "Preview or Producer differs")
    with zipfile.ZipFile(archive) as z:z.extractall(a.output)
    installed=a.output/archive.stem
    for n in ("llm-worker.jar","worker.example.json"):
        kit.need(kit.file_hash(a.root/"chat-worker"/n)==m["sha256"][n],"Host and consumed Preview bytes differ")
    hashes={archive.name:kit.file_hash(archive)}; ids={}
    for key,im in m["images"].items():
        path=a.assets/im["asset"]
        kit.verify_image(path,im)
        kit.need(subprocess.run(["docker","image","inspect",im["tag"]],capture_output=True).returncode!=0,
                 "Release proof must load into a fresh store")
        hashes[path.name]=im["sha256"]
    proof=installed_proof(a,installed,m)
    ids={k:proof["providers"][model]["imageId"] for k,(model,_,_) in kit.MODELS.items()}
    result=dict(passed=True,gitCommit=a.commit,version=a.version,files=hashes,proof=m["proof"],
                jarSha256=proof["hostJarSha256"],images=ids,hostBuild=source["hostBuild"])
    (a.output/"release-proof.json").write_bytes(kit.encoded(result)+b"\n")


if __name__=="__main__":
    p=argparse.ArgumentParser(description=__doc__)
    for k in ("assets","output","root","receipt","gateway-fixture","client-wheel"):p.add_argument("--"+k,type=Path,required=True)
    for k in ("version","commit"):p.add_argument("--"+k,required=True)
    for k in ("producer-attempt","run-id"):p.add_argument("--"+k,type=int,required=True)
    consume(p.parse_args())
