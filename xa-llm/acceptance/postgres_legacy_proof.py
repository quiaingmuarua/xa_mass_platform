"""Official v4.29.0 to PostgreSQL. No live vendor, credential or installation."""
from argparse import ArgumentParser, Namespace
from contextlib import ExitStack
import hashlib
import os
from pathlib import Path
import tempfile

from archives import local_receipt, require, verified_runtime
from candidate_host import stop_process
from fixture_channels import approve_file
from remote_hosts import API, HOSTS, install
from sdk_evidence import client
from simulator_proof import Simulator
from standard_runtime import standard_runtime


def verify(args, root):
    require(hashlib.sha256(args.release.read_bytes()).hexdigest() ==
            "8dc7a85a76f333ca7406d3cf320830a62a067d41169f207ea641276842edd821", "Unexpected Release")
    prior = Namespace(runtime_zip=args.release, candidate=local_receipt(args.release,root/"release.json"))
    _, previous, _ = verified_runtime(prior,root/"release")
    args.candidate = local_receipt(args.runtime_zip,root/"candidate.json")
    runtime = verified_runtime(args,root/"current")
    work = root/"work"
    work.mkdir()
    (work/"hosts").write_text("127.0.0.1 localhost\n")
    options = Namespace(gateway_fixture=Path("distribution/server").resolve(), redis_image=None,
                        remote_management=True,managed=True,provider_affinity=True,v429=True,import_from=previous,deploy_import=args.deploy_import,
                        importer=args.importer or runtime[0]/"tools/xa-mass-import.jar")
    catalog = {"enabled":True,"candidate-count":16,"member-creation-enabled":True}
    markers = {k:"sk-fake-"+k for k in ("pro-a","pro-b","max")}
    with ExitStack() as stack:
        sim = Simulator(stack,work)
        api,run,witness,gate,_ = stack.enter_context(standard_runtime(
            options,work,markers,{"redis":{}},runtime,catalog=catalog))
        children, token = install(api,run,witness,gate,sim,work,args.host_jar.resolve(),stack,12,v429=True)
        run.wait_for(lambda: len(api.http(run.url,HOSTS)["managers"])==2,60,"v4.29 managers")
        sim.control("behavior",account="pro-a",firstMs=20,intervalMs=10,chunks=3)

        def turn():
            with client(run.url,token) as sdk:
                with sdk.messages.create(model="flash",stream=True,max_tokens=32,
                        messages=[dict(role="user",content="migration-probe")]) as stream:
                    mid = stream.response.headers["x-xa-message-id"]
                    require(list(stream)[-1].type=="message_stop","Missing terminal")
            return mid

        run.wait_for(lambda: len(run.workers("chat-workers"))>=16,60,"v4.29 supply")
        ids = sorted(w["workerId"] for w in run.workers("chat-workers",100))
        turn()
        print("PASS v4.29.0 old personal key and two remote suppliers",flush=True)
        for _,child in children.values():
            stop_process(child)
        run.restart()
        approvals = api.http(run.url,API+"/supply/approvals")["approvals"]
        require(len(approvals)==2 and not any(a.get("review") for a in approvals),"Missing fingerprints cannot be approved")
        for prior in approvals:
            approval = {k: prior[k] for k in ("providerUserId","hostKey","apiProvider","definitionId")}
            revision = api.http(run.url,API+"/supply/approvals")["revision"]
            api.http(run.url,API+"/supply/approvals/remove",dict(approval,revision=revision))
        for i,(name,(start,_)) in enumerate(children.items()):
            command = ["java","-jar",str(args.host_jar.resolve()),"--config","worker.json"]
            approve_file(api,run,"supplier"+("a" if i==0 else "b"),command,work/name)
            start()
        run.wait_for(lambda: len(api.http(run.url,HOSTS)["managers"])==2,60,"PG managers")
        run.wait_for(lambda: run.network_connected(ids),60,"original worker registrations")
        require(sorted(w["workerId"] for w in run.workers("chat-workers",100)) == ids,"Registration changed")
        def eligible():
            states = run.observe("/worker-groups/chat-workers/workers:scheduling-observe",ids)
            return all(states.get(i) == "hot-score-overdue" for i in ids)
        run.wait_for(eligible,100,"eligible reconnected suppliers")
        mid = turn()
        def receipt():
            rows = api.http(run.url,API+"/usage/history?messageId="+mid)["rows"]
            return rows and rows[0]["call"]
        run.wait_for(receipt,10,"durable receipt")
        result = receipt()
        require(result["actualApiProvider"]=="remote-a" and result["receiptVerified"] and result["terminalWritten"],
                "Delivery or provider mismatch")
        print("PASS ambiguous grant blocked, old approvals pending, original key and channel after PG import",flush=True)


if __name__ == "__main__":
    p=ArgumentParser()
    p.add_argument("--deploy-import",action="store_true")
    for name in ("release","runtime-zip","host-jar","importer"):
        p.add_argument("--"+name,type=Path,required=name!="importer")
    os.umask(0o077)
    with tempfile.TemporaryDirectory() as temp:
        verify(p.parse_args(),Path(temp))
