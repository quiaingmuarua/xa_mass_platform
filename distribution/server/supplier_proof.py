"""Loopback supplier acceptance. Run next to the source launcher with staged Preview artifacts."""
from __future__ import annotations

import hashlib
import json
import os
from pathlib import Path
import secrets
import struct
import tempfile
import uuid

from local_runtime import LocalRun, parse_arguments, resolve
from preview_supplier import INFERENCE, MANAGEMENT, SUPPLIER, private_file

MANAGER = "supply02"


def check(condition, message):
    if not condition:
        raise AssertionError(message)


def manager(run, account, key):
    path = run.chat_private / account
    path.mkdir(mode=0o700)
    name = "manager-" + account
    cfg = dict(hostKey=name, runtimeApiBaseUrl=run.supplier.gateway.worker_url, statusFile="status.json",
               providerAccessKeyFile=str(key), requireQualifiedChannels=True,
               management=dict(enabled=True, revision=1), providers={}, apiProviders={})
    file = private_file(path / "worker.json", cfg)
    run.launch(name, [*run.supplier.java_host, "--config", str(file)], dict(run.environment))

    def online():
        return next((entry for entry in run.supplier.api("/llm/supply/hosts")["managers"]
                     if entry["hostKey"] == name and entry["providerUserId"] == account), None)
    run.wait_for(online, 35, "Manager registration")
    return online()


def demo_key(run):
    api = run.supplier.api
    path = "/llm/consumption/groups"

    def apply(**change):
        current = api(path)
        draft = dict(revision=current["revision"], definitionRevision=current["definitionRevision"], **change)
        review = api(path + "/review", draft)
        api(path, dict(draft, confirmation=review["confirmation"]))

    apply(group=dict(id="demo", name="Demo", revision=0, enabled=True, description="", recommended=False,
                     defaults={}, channels={"preview-fixture": dict(scope="selected", models=["preview-chat"])}))
    apply(userId="1000", groupId="demo")
    return api("/llm/keys", dict(name="demo", assignments={"preview":"preview-fixture"},
                                 authorization=api("/llm/consumption")["authorization"]))["token"]


def identify(gate, key, worker, expected):
    # The gateway authenticates the user, the Server compares only the existing registration.
    code, stream = gate.websocket(key)
    check(code == 101, f"Owner WebSocket upgrade failed ({code})")
    with stream:
        data = json.dumps(dict(dst="ADAPTER", forward="", messageType="worker.connection.identify",
                              diagnosticCode="", payload="null", sourceId=worker, src="WORKER")).encode()
        mask = secrets.token_bytes(4)
        stream.sendall(b"\x81\xfe" + struct.pack("!H",len(data)) + mask +
                       bytes(c ^ mask[i % 4] for i,c in enumerate(data)))
        with stream.makefile("rb") as reader:
            header = reader.read(2)
            check(len(header) == 2 and header[0] == 0x81, "Missing Worker command")
            length = struct.unpack("!H", reader.read(2))[0] if header[1] == 126 else header[1]
            check(0 < length <= 2048, "Unexpected Worker command size")
            command = json.loads(reader.read(length))
            check(command.get("messageType") == expected and command.get("payload") == "null",
                  f"Expected {expected}, received {command.get('messageType')}")


def verify(run, probe):
    supplier, gate = run.supplier, run.supplier.gateway
    api = supplier.api
    key = supplier.account(SUPPLIER, [INFERENCE]).read_text()
    other = supplier.account(MANAGER, [MANAGEMENT])
    other_manager = manager(run, MANAGER, other)
    check(not api("/me", key=key)["projectIds"], "Supplier unexpectedly needs Project access")

    def deny(group, token):
        item = dict(workerKind="CLIENT_KEY", transportType="WEBSOCKET", workerProperties={"clientWorkerKey":"wrong-group"})
        for suffix, body in [("",item),("-batch",[item])]:
            code, _, _ = gate.request("127.0.0.1","POST",f"/api/v1/worker-groups/{group}/workers:prepare{suffix}",
                                      token,headers={"Content-Type":"application/json"},body=json.dumps(body))
            check(code == 403, f"Expected a group denial for {group}{suffix}, got {code}")

    deny(MANAGEMENT, key)
    deny(INFERENCE, other.read_text())
    deny(INFERENCE, "xak_dev_1001")
    body = dict(workerKind="CLIENT_KEY", transportType="WEBSOCKET", workerProperties={"clientWorkerKey":"known"})
    code, raw, _ = gate.request("127.0.0.1","POST",f"/api/v1/worker-groups/{INFERENCE}/workers:prepare",
                                key,headers={"Content-Type":"application/json"},body=json.dumps(body))
    check(code == 200, f"Authorized Prepare returned {code}")
    known = json.loads(raw)["workerId"]
    identify(gate, key, known, "platform.worker.properties.snapshot")
    mine = "/me/worker-groups/" + INFERENCE
    own = api(mine, key=key)
    check(known in own and set(own) <= {known, *run.chat_workers.values()}, "Supplier observation escaped ownership")
    for token in (other.read_text(), "xak_dev_1000"):
        check(gate.request("localhost", "GET", "/api/v1" + mine, token)[0] == 403, "Cross-Group observation")
    identify(gate, other.read_text(), known, "worker.connection.close")
    identify(gate, key, str(uuid.uuid4()), "worker.connection.close")
    from local_runtime import http
    trusted = http(run.host, "/lab/v1/workers")["workers"][0]["workerId"]
    identify(gate, key, trusted, "worker.connection.close")
    print("PASS disjoint grants, zero Projects, single and batch denial, trusted and unknown IDs rejected", flush=True)
    token = demo_key(run)

    def call(text):
        body = dict(model="preview-chat", max_tokens=32, messages=[dict(role="user", content=text)])
        status, _, _ = gate.request("localhost","POST","/api/v1/llm/v1/messages",
                                    credential=token, headers={"Content-Type":"application/json",
                                             "anthropic-version":"2023-06-01"},body=json.dumps(body))
        return status, probe / (hashlib.sha256(text.encode()).hexdigest()+".receipt.json")

    status, receipt = call("before")
    check(status == 200 and receipt.is_file(), f"Missing upstream receipt before withdrawal ({status})")
    path = f"/users/{SUPPLIER}/worker-groups"
    api(path, dict(workerGroupIds=[INFERENCE,MANAGEMENT]),"PUT")
    target = manager(run, SUPPLIER, supplier.state / (SUPPLIER+".key"))
    for owner, expected in ((key, target), (other.read_text(), other_manager)):
        sample = api("/me/worker-groups/" + MANAGEMENT, key=owner)
        check(set(sample) == {expected["workerId"]}, "Same-Group supplier identity leak")
    api(path, dict(workerGroupIds=[MANAGEMENT]), "PUT")
    check(api("/me",key=key)["workerProvider"], "Lost manager grant")
    deny(INFERENCE, key)
    check(gate.request("localhost", "GET", "/api/v1" + mine, key)[0] == 403, "Retained observation after withdrawal")
    identify(gate, key, known, "platform.worker.properties.snapshot")
    api("/llm/supply/hosts/observe",dict(**target,operation="DESCRIBE",offset=0))
    api(path,dict(workerGroupIds=[]),"PUT")
    check(not api("/me",key=key)["workerProvider"], "Clearing grants changed login or left access")
    deny(INFERENCE,key)
    deny(MANAGEMENT,key)
    identify(gate, key, known, "platform.worker.properties.snapshot")
    api("/llm/supply/hosts/observe",dict(**target,operation="DESCRIBE",offset=0))
    status, after = call("after")
    check(status == 200 and after.is_file(), f"Registered inference Worker lost access ({status})")
    identify(gate, other.read_text(), known, "worker.connection.close")
    api(f"/users/{SUPPLIER}/enabled", {"enabled": False})
    check(gate.websocket(key)[0] in (401,403), "Cleared key still authenticates")
    print("PASS owner reconnect, Manager RPC and model delivery after clearing all grants, revoked key rejected", flush=True)


def main():
    with tempfile.TemporaryDirectory(prefix="supplier-proof-") as work:
        scope = "test_products_" + uuid.uuid4().hex
        settings = resolve(parse_arguments(["--work-dir", work, "--redis-url", os.environ["XA_MASS_REDIS_URL"],
            "--redis-scope", scope, "--java-count","demo-sim=2","--java-count","app-a-sim=1","--java-count","app-b-sim=1"]))
        settings.update(temporary_scope=True,chat_proof_dir=work)
        with LocalRun(settings) as run:
            verify(run,Path(work))


if __name__ == "__main__":
    main()
