"""One offline Basic cutover and two independent admission controls on packaged Runtime."""
from argparse import Namespace
from contextlib import ExitStack
from hashlib import sha256
import json
from pathlib import Path
import runpy
import secrets
import subprocess
from uuid import uuid4

import yaml

from builtin_proof import hold, ready, verify_unbound
from candidate_host import CandidateHost
from messages_proof import check, upstream
from sdk_evidence import client, measure
from shared_capacity import Origin
from standard_runtime import standard_runtime


HAIKU = "claude-haiku-4.5"
GEMINI = "gemini-3.1-flash-lite"
OLD = {HAIKU: "copilot/" + HAIKU, GEMINI: "google/models/" + GEMINI}
PAIRS = {"github-copilot": HAIKU, "google-free": GEMINI}
LLM = "/api/v1/llm"


def personal_keys(api, run, host, witness):
    def post(path, body, expected=200):
        return api.http(run.url, LLM + path, body, expected=expected)

    def define(kind, name, **values):
        path = "/supply/definitions"
        rev = api.http(run.url, LLM + path)["revision"]
        post(path + "/" + kind, dict(revision=rev, operation="create", id=name, **values), 201)

    for maker in ("anthropic", "example"):
        define("model-providers", maker, displayName=maker)
    for model in (HAIKU, "flash", "flash-coding"):
        define("models", model, modelProvider="anthropic" if model == HAIKU else "example")
    for index, (name, spec) in enumerate(host.config["apiProviders"].items()):
        define("channels", name, displayName=name, addressMode="host", authentication="bearer",
               modelMapping=spec["modelMapping"])
        spec.update(definitionId=name, definitionRevision=1)
        post("/supply/approvals", dict(revision=index, providerUserId="provider", hostKey=host.config["hostKey"],
                                      apiProvider=name, definitionId=name))
    post("/consumption/grants/root1", dict(revision=0, channels=["first", "second"]))
    keys = {channel: post("/keys", dict(name=channel, assignments=assignments))["token"]
            for channel, assignments in (("first", dict(anthropic="first", example="first")),
                                         ("second", dict(anthropic="second")))}
    witness.add_credentials(keys)
    return keys


def exercise(args, work, runtime, create_user, personal, proof):
    work.mkdir(mode=0o700)
    actual = {"github-copilot": HAIKU, "direct-01": "flash", "subscription-01": "flash-coding"}
    actual.update({"alternate": HAIKU} if personal else {"google-free": GEMINI})
    wire = {"direct-01": "vendor/flash", "subscription-01": "vendor/flash",
            "github-copilot": OLD[HAIKU], "alternate": "vendor/haiku-45", "google-free": OLD[GEMINI]}
    models = {p: m if personal else OLD.get(m, m) for p, m in actual.items()}
    catalog = {"enabled": True, "channel-id": "project-rpc-llm-identity", "candidate-count": 16,
               "default-model": models["github-copilot"],
               "models": [{"id": m, "coding-only": m == "flash-coding"} for m in dict.fromkeys(models.values())]}
    settings = Namespace(gateway_fixture=args.gateway_fixture, redis_image=args.redis_image)
    secrets_by_id = {p: secrets.token_hex(24) for p in models}
    secrets_by_id["input"] = secrets.token_hex(24)
    with ExitStack() as stack:
        api, run, witness, gate, basic = stack.enter_context(
            standard_runtime(settings, work, secrets_by_id, proof, runtime, catalog=catalog, personal=personal))
        credential = create_user(api, run, witness, "provider", supply=True) if personal else basic
        host = CandidateHost(work, args.candidate_host, gate, credential, {}, {}, api, run)
        origins = {p: Origin([wire[p]]) for p in models}
        endpoint, (requests, _, _) = stack.enter_context(upstream(
            gate, None, secrets_by_id["input"], instances={secrets_by_id[p]: origins[p] for p in origins}))
        stack.callback(host.stop)
        host.aliases = {p: (p,) for p in models}
        host.config.update(providers={}, apiProviders={})
        for p, m in models.items():
            key = host.dir / (p + ".key")
            key.write_text(secrets_by_id[p])
            key.chmod(0o600)
            instance = dict(models=[m], apiKeyFile=key.name, maxParallel=1, clientWorkerKeys=["retained-" + p],
                            usageType="subscription" if p == ("subscription-01" if personal else "direct-01")
                            else "pay-as-you-go")
            host.config["providers"][p] = instance
            if not personal and p == "github-copilot":
                instance.update(endpoint=endpoint, authentication="bearer")
            else:
                channel = ("second" if p == "alternate" else "first") if personal else p
                instance.update(apiProvider=channel)
                spec = host.config["apiProviders"].setdefault(
                    channel, dict(endpoint=endpoint, authentication="bearer", modelMapping={}))
                spec["modelMapping"][m] = wire[p]
        proof["stage"] = "credentials"
        tokens = personal_keys(api, run, host, witness) if personal else {"first": api.key}
        sdks = {k: stack.enter_context(client(run.url, token)) for k, token in tokens.items()}

        def start(path, expected):
            host.config = json.loads(path.read_text())
            host.start("-jar", host.jar, "--config", path)
            ids = host.connected(tuple(expected))
            workers = {w["workerId"]: w["workerProperties"] for w in run.workers("chat-workers")}
            check(set(workers) == set(ids.values()) and all(
                json.loads(workers[ids[p]]["chat.models"]) == [m] for p, m in expected.items()), "Worker identity")
            return ids

        def send(model, status, channel="first", coding=False):
            marker = uuid4().hex
            raw = ('{ "model":"%s", "messages":[{"role":"user","content":"%s"}],'
                   '"max_tokens":32,"extra":{"model":"untouched","num":1.20e+1}}' % (model, marker)).encode()
            headers = {"Content-Type": "application/json", "anthropic-version": "2023-06-01"}
            if coding:
                headers.update({"User-Agent": "claude-cli/1", "x-claude-code-session-id": uuid4().hex})
            count = len(requests)
            code, data, response = gate.request("localhost", "POST", LLM + "/v1/messages", tokens[channel],
                                                headers=headers, body=raw)
            if status == "unbound":
                evidence = proof.setdefault("unbound", {})[model] = {}
                verify_unbound(run, api, model, code, response, len(requests) - count, evidence)
                return
            proof["lastHttp"] = dict(expected=status, actual=code)
            check(code == status, f"Expected HTTP {status}, received {code}")
            if status != 200:
                check(len(requests) == count, "Ineligible request reached an origin")
            else:
                check(len(requests) == count + 1 and json.loads(data)["model"] == "origin-reported-name",
                      "Native response or request count")
            return marker, raw

        def verify(provider, model, channel="first"):
            found = api.http(run.url, LLM + "/v1/models", key=tokens[channel])["data"]
            names = [item["id"] for item in found]
            check(names.count(model) == 1 and set(names) <= set(models.values()), "Unexpected discovery")
            marker, raw = send(model, 200, channel)
            sent = raw.replace(json.dumps(model).encode(), json.dumps(wire[provider]).encode(), 1)
            check(origins[provider].calls[marker].digest == sha256(sent).digest(), "Unexpected wire change")
            row = measure(sdks[channel], model, [dict(role="user", content=uuid4().hex)],
                          {ids[provider]}, observe_model=True, max_tokens=32)
            path = LLM + "/usage?model=" + model
            run.wait_for(lambda: api.http(run.url, LLM + "/usage?scope=global")["summary"]["active"] == 0,
                         10, "Usage settlement")
            receipt, = [r for r in api.http(run.url, path)["recent"] if r["messageId"] == row["messageId"]]
            check(receipt["workerId"] == ids[provider] and receipt["receiptVerified"] and receipt["terminalWritten"]
                  and receipt["requestedModel"] == receipt["model"] == model
                  and receipt["upstreamRequestModel"] == wire[provider]
                  and receipt["upstreamModel"] == row["responseModel"] == "origin-reported-name"
                  and (not personal or receipt["apiProvider"] == channel), "Identity receipt mismatch")

        proof["stage"] = "registration"
        source = host.write("worker.json", host.config)
        ids = start(source, models)
        proof["stage"] = "verify-original"
        if personal:
            verify("github-copilot", HAIKU)
            verify("alternate", HAIKU, "second")
        else:
            for p in PAIRS:
                verify(p, models[p])
            proof["stage"] = "cutover"
            host.stop_and_observe(ids)
            operator = runpy.run_path(str(Path(__file__).resolve().parents[2] / "distribution/server/chat_reference.py"))
            def convert(file, output):
                operator["migrate_model_ids"](file, output)
                result = subprocess.run([*host.java, "-jar", host.jar, "--config", output, "--check", "--supply-summary"],
                                        capture_output=True, check=True, timeout=20)
                return json.loads(result.stdout)

            # A legacy loopback endpoint with no credential keeps its implicit HTTP authentication.
            local = json.loads(source.read_text())
            local["providers"]["github-copilot"] = dict(
                endpoint="http://127.0.0.1:1/v1/messages", models=[OLD[HAIKU]], maxParallel=1)
            checked = convert(host.write("loopback.json", local), host.dir / "loopback.candidate.json")
            check(not checked["providers"]["github-copilot"]["credentialConfigured"]
                  and checked["apiProviders"]["github-copilot"]["authentication"] == "none", "Loopback credential")
            candidate = host.dir / "worker.candidate.json"
            declaration = convert(source, candidate)
            for p, m in PAIRS.items():
                check(declaration["providers"][p]["models"] == [m]
                      and declaration["apiProviders"][p]["modelMapping"] == {m: OLD[m]}, "Candidate mapping")

            def replace_catalog():
                path = work / "inputs/llm.yaml"
                overlay = yaml.safe_load(path.read_text())
                operator["rename_catalog"](overlay["xa"]["mass"]["scenarios"]["llm"],
                                           [{"from": old, "to": new} for new, old in OLD.items()])
                path.write_text(yaml.safe_dump(overlay))

            run.replace_stopped_config(replace_catalog)
            models.update(actual)
            check(start(candidate, actual) == ids, "Worker changed across cutover")
            proof["stage"] = "verify-renamed"
            for p, m in PAIRS.items():
                send(OLD[m], 400)
                verify(p, m)

        proof["stage"] = "coding"
        send("flash-coding", 403)
        marker, _ = send("flash-coding", 200, coding=True)
        check(marker in origins["subscription-01"].calls, "Coding model went to wrong provider")

        def saturate(busy, idle):
            proof["stage"] = "saturated-" + actual[busy]
            wid = ids[busy]
            with hold(sdks["first"], secrets_by_id, origins, actual[busy], {wid},
                      wire={wid: (origins[busy], wire[busy])}):
                ready(run, api, {ids[idle]})
                send(actual[busy], "unbound")

        saturate("direct-01", "subscription-01")
        if personal:
            saturate("github-copilot", "alternate")
            proof["stage"] = "revocation"
            api.http(run.url, LLM + "/consumption/grants/root1", dict(revision=1, channels=["second"]))
            send(HAIKU, 403)
        proof["stage"] = "shutdown"
        host.stop_and_observe(ids)
        # Two successful calls per model and phase, one coding call and one call per held slot.
        expected_calls = (2 * 2 + 1 + 2) if personal else (2 * 2 * 2 + 1 + 1)
        check(len(requests) == expected_calls and all(not o.unexpected for o in origins.values()),
              "Unexpected upstream invocation")
        proof.update(workers=len(ids), upstreamCalls=len(requests))
    proof["stage"] = "verified"


def prove(args, work, runtime, create_user, results):
    for mode in ("cutover", "personal"):
        results[mode] = {"redis": {}, "stage": "setup"}
        exercise(args, work / mode, runtime, create_user, mode == "personal", results[mode])
