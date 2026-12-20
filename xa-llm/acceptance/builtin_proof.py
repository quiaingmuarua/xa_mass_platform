"""Static XA LLM supply on the standard Runtime. Only isolated, owned fixtures."""
from argparse import Namespace
from contextlib import ExitStack, contextmanager
from hashlib import sha256
import json
import secrets
from urllib.parse import urlencode
from uuid import uuid4

from candidate_host import CandidateHost
from gateway_process import native_origin
from messages_proof import check, upstream
from sdk_evidence import client
from shared_capacity import A, B, C, Origin
from standard_runtime import FIXTURE_MODEL, standard_runtime


def prove(args, work, runtime, consumers, supplier, results):
    for name in ("local", "mixed"):
        results[name] = {"redis": {}, "stage": "setup"}
        scenario(args, work / name, runtime, consumers, supplier, name == "mixed", proof=results[name])
    results["channels"] = {"redis": {}, "stage": "channels"}
    channels(args, work / "channels", runtime, consumers, supplier, proof=results["channels"])


def ready(run, api, expected):
    def observed():
        pool = api.http(run.url, "/api/v1/runtime-view/worker-groups/chat-workers/pools:observe",
                        {"poolName": "chat-model-target", "sampleLimit": 16})
        return expected <= {r["workerId"] for r in pool["samples"] if r["ready"] and not r["expiredPending"]}
    run.wait_for(observed, 15, "ready supply before affinity check")


def verify_unbound(run, api, model, status, headers, origin_calls, evidence):
    """The five-second Item expiry and the stream binding timer can finish in either order."""
    lower = {k.lower(): v for k, v in headers.items()}
    message = lower.get("x-xa-message-id")
    evidence.update(http=status, admitted=bool(message), workerHeader="x-xa-worker-id" in lower,
                    upstreamCalls=origin_calls)
    check(status in (502, 504) and message and not evidence["workerHeader"] and origin_calls == 0,
          "Expected admitted, unbound request with no origin traffic")
    # Another request can still be holding the only matching slot. Wait for this ID, not global idle.
    path = "/api/v1/llm/usage?" + urlencode({"scope": "global", "messageId": message})
    rows = []

    def observed():
        rows[:] = api.http(run.url, path)["recent"]
        return bool(rows)

    run.wait_for(observed, 10, "Unbound request Usage")
    check(len(rows) == 1, "Expected exactly one unbound Usage record")
    row = rows[0]
    evidence.update(durationMs=row["durationMs"], outcome=row["outcome"], reason=row["reason"])
    expected = ("timeout", "binding") if status == 504 else ("execution_error", "execution")
    check(row["messageId"] == message and row["model"] == model and row["submitted"]
          and row["gatewayStatus"] == status and row["durationMs"] >= 5000
          and (row["outcome"], row["reason"]) == expected and row.get("workerId") is None
          and row.get("upstreamStatus") is None and not row["receiptVerified"]
          and not row["terminalWritten"] and not row["writeFailed"], "Unexpected unbound Usage")


def channels(args, work, runtime, consumers, supplier, inspect=None, *, proof=None):
    """Six seats, four independent keys, two HTTPS channels using native Messages."""
    work.mkdir(mode=0o700)
    if proof is None:
        proof = {"redis": {}, "stage": "channels"}
    alias = "claude-sonnet-5"
    unlisted, unsupplied = "supply-only", "catalog-only"
    makers = {A: "maker-a", B: "maker-b"}
    settings = Namespace(**dict(vars(args), model_targets=[(A, 6), (B, 2), (C, 2), (unsupplied, 0)], provider_affinity=True,
                                input_limit=32 * 1024 * 1024, model_aliases={A: [alias]}, model_providers=makers, coding=(B,)))
    routes = {"direct": {A: "upstream-a", B: "upstream-b", unlisted: "future"},
              "gateway": {A: "vendor/upstream-a", C: "vendor/upstream-c", unlisted: "vendor/future"}}
    ids, origins, fixtures = {}, {}, {}
    keys = {f"{route}-0{n}": secrets.token_hex(24) for route in routes for n in (1, 2)}
    keys.update(input=secrets.token_hex(24), session=uuid4().hex)
    with ExitStack() as stack:
        def configure(gate, route="direct", directory=work):
            providers, instances = {}, {}
            for name in (route + "-01", route + "-02"):
                models = sorted(routes[route]) if name.endswith("01") else [A]
                origins[name] = Origin([routes[route][m] for m in models])
                instances[keys[name]] = origins[name]
                key = directory / (name + ".key")
                key.write_text(keys[name])
                key.chmod(0o600)
                providers[name] = dict(apiProvider=route, models=models, apiKeyFile=key.name,
                                       maxParallel=2 if name.endswith("01") else 1, usageType="self-hosted")
            url, fixtures[route] = stack.enter_context(upstream(gate, instances=instances,
                                                                api_key=route == "gateway"))
            spec = dict(endpoint=url, authentication="bearer" if route == "direct" else "x-api-key",
                        modelMapping=routes[route])
            config = dict(hostKey="local" if route == "direct" else "remote", apiProviders={route: spec},
                          providers=providers)
            if route == "gateway":
                return config
            file = work / "builtin.json"
            file.write_text(json.dumps(config))
            return file

        api, run, witness, gate, _ = stack.enter_context(
            standard_runtime(settings, work, keys, proof, runtime, built_in=configure))
        user = consumers(api, run, witness)
        run.check_access(user, proof)
        detail = "/api/v1/llm/configuration?include=supply"
        check(gate.request("localhost", "GET", detail)[0] == 401
              and gate.request("localhost", "GET", detail, user)[0] == 403, "Supply visibility")
        supply = api.http(run.url, detail)["builtInSupply"]
        check(supply["deployment"] == "built-in" and supply["hostKey"] == "local"
              and supply["apiProviders"] == {"direct": {"modelMapping": routes["direct"], "authentication": "bearer"}}
              and set(supply["providers"]) == {"direct-01", "direct-02"}
              and sum(p["maxParallel"] for p in supply["providers"].values()) == 3
              and all(p["credentialConfigured"] for p in supply["providers"].values())
              and not any(k in json.dumps(supply) for k in ("endpoint", "apiKeyFile", ".key", *keys.values())),
              "Built-in supply disclosure or missing declaration")
        check(api.http(run.url, "/api/v1/llm/catalog", key=user)["modelProviders"] == makers, "Catalog makers")
        # This fixture also exercises the opt-in 32 MiB transfer, with the packaged Worker service heap.
        host = CandidateHost(work, args.candidate_host, gate, supplier(api, run, witness), {}, {}, api, run, heap_mib=256)
        stack.callback(host.stop)
        host.config.update(configure(gate, "gateway", host.dir))
        host.aliases = {"gateway-01": ("r1", "r2"), "gateway-02": ("r3",)}
        host.start_host(preserve=False)
        host.connected(("r1", "r2", "r3"))
        for worker in run.workers("chat-workers"):
            facts = worker["workerProperties"]
            name, route = facts["llm.providerId"], facts["llm.apiProvider"]
            check(name.startswith(route + "-") and facts["llm.usageType"] == "self-hosted"
                  and json.loads(facts["chat.models"]) == (sorted(routes[route]) if name.endswith("01") else [A]),
                  "Worker published the wrong model identity")
            ids[worker["workerId"]] = name
        check(len(ids) == 6 and set(ids.values()) == set(origins), "Incomplete channel roster")

        def route_for(worker):
            return ids[worker].split("-")[0]

        sdk = stack.enter_context(client(run.url, api.key))
        check([m.id for m in sdk.models.list(limit=1000).data] == [A, alias, C, unsupplied], "Discovery followed supply")

        def probe(model):
            raw = json.dumps(dict(model=model, messages=[dict(role="user", content=uuid4().hex)], max_tokens=32))
            status, _, headers = gate.request("localhost", "POST", "/api/v1/llm/v1/messages", user,
                headers={"Content-Type": "application/json", "anthropic-version": "2023-06-01"}, body=raw)
            return status, {key.lower(): value for key, value in headers.items()}

        status, headers = probe(unlisted)
        check(status == 400 and "x-xa-message-id" not in headers and not api.http(run.url, "/api/v1/projects/chat/tasks")["tasks"]
              and not any(fixtures.values()), "Unlisted supply created work")
        status, headers = probe(unsupplied)
        proof["catalogDeadline"] = {}
        verify_unbound(run, api, unsupplied, status, headers, sum(map(len, fixtures.values())),
                       proof["catalogDeadline"])
        proof.update(unlistedRejected=True, unsuppliedDeadline=True, probeUpstreamCalls=0)
        receipts = []
        wire = {wid: (origins[name], routes[route_for(wid)][A]) for wid, name in ids.items()}

        @contextmanager
        def turn(requested=A, session=None, kind="independent"):
            with hold(sdk, keys, origins, requested, ids, session=session, kind=kind, wire=wire) as row:
                receipts.append((*row, requested))
                yield row[0]

        with turn(alias, keys["session"], "initial") as preferred:
            pass
        with ExitStack() as live:
            held = {}
            for _ in ids:
                seat = live.enter_context(ExitStack())
                held[seat.enter_context(turn())] = seat
            check(held.keys() == ids.keys(), "Expected six simultaneous bindings")
            for name, origin in origins.items():
                check(origin.active == (2 if name.endswith("01") else 1), "Instance capacity mismatch")
            free = next(w for w in held if route_for(w) != route_for(preferred))
            held[free].close()
            ready(run, api, {free})
            with turn(A, keys["session"], "borrowed") as borrowed:
                check(borrowed == free, "Borrow escaped available capacity")
            # Keep demand active during refill. An idle Task need not replenish all six seats.
            held[preferred].close()
            ready(run, api, {preferred})
            with turn(A, keys["session"], "reused") as again:
                check(ids[again] == ids[preferred], "Alias and actual model lost affinity")

        for requested, route in ((B, "direct"), (C, "gateway")):
            marker = uuid4().hex
            raw = ('{ "model":"%s", "messages":[{"role":"user","content":"%s"}],'
                   '"max_tokens":32,"extra":{"model":"untouched","num":1.20e+1}}' % (requested, marker)).encode()
            headers = {"Content-Type": "application/json", "anthropic-version": "2023-06-01"}
            if requested == B:
                check(gate.request("localhost", "POST", "/api/v1/llm/v1/messages", user,
                                   headers=headers, body=raw)[0] == 403, "Missing coding restriction")
                headers.update({"User-Agent": "claude-cli/1", "x-claude-code-session-id": uuid4().hex})
            status, data, _ = gate.request("localhost", "POST", "/api/v1/llm/v1/messages", user,
                                           headers=headers, body=raw)
            sent = raw.replace(json.dumps(requested).encode(), json.dumps(routes[route][requested]).encode(), 1)
            check(status == 200 and json.loads(data)["model"] == "origin-reported-name"
                  and origins[route + "-01"].calls[marker].digest == sha256(sent).digest(), "Raw model token isolation")
        with client(run.url, user) as ordinary:
            message = ordinary.messages.create(model=A, messages=[dict(role="user", content=uuid4().hex)], max_tokens=32)
            check(message.model == "origin-reported-name" and message.stop_reason == "end_turn", "Native JSON")
        path = "/api/v1/llm/usage"
        run.wait_for(lambda: api.http(run.url, path + "?scope=global")["summary"]["active"] == 0, 10, "Usage settlement")
        personal = api.http(run.url, path, key=user)["recent"]
        check(all(not {"provider", "preferredProvider", "apiProvider", "usageType"}.intersection(r) for r in personal)
              and any(r.get("upstreamRequestModel") and r["model"] == A for r in personal), "Usage visibility")
        rows = {r["messageId"]: r for r in api.http(run.url, path + "?model=" + A)["recent"]}
        for wid, mid, kind, requested in receipts:
            row = rows[mid]
            route = route_for(wid)
            check(row["workerId"] == wid and row["selection"] == kind and row["receiptVerified"]
                  and row["terminalWritten"] and row["requestedModel"] == requested and row["model"] == A
                  and row["upstreamRequestModel"] == routes[route][A] and row["upstreamModel"] == "origin-reported-name"
                  and row["apiProvider"] == route and row["usageType"] == "self-hosted"
                  and row["provider"] == ("local/" if route == "direct" else "remote/") + ids[wid], "Usage correlation")
        proof["largeInput"] = verify_long_channels(run, gate, api, user, routes, origins, ids, keys["input"])
        count = len(receipts) + 3 + len(proof["largeInput"])
        check(sum(map(len, fixtures.values())) == count and all(not o.unexpected for o in origins.values()),
              "Unexpected submission count")
        proof.update(verifiedStreams=len(receipts), submissions=count, instances=4, simultaneousWorkers=6,
                     peakByInstance={k: v.peak for k, v in origins.items()}, mixedBorrowAndReturn=True)
        api.http(run.url, "/api/v1/roles", dict(id="route-viewer", label="Viewer",
                 permissions=["chat.use", "runtime.view"]), expected=201)
        api.http(run.url, "/api/v1/users", dict(userId="view1", displayName="Viewer",
                 role="route-viewer", projectIds=["chat"]))
        run.viewer_key = api.http(run.url, "/api/v1/users/view1/access-key", method="POST")["accessKey"]
        witness.add_credentials({"viewer": run.viewer_key})
        api.http(run.url, path + "?scope=global", key=run.viewer_key, expected=403)
        sample = api.http(run.url, "/api/v1/runtime-view/worker-groups/chat-workers/workers:preview",
                          100, key=run.viewer_key)["workers"]
        check(len(sample) == 6 and all(not w["platformProperties"] and set(w["workerProperties"]) ==
              {"llm.hostKey", "llm.providerId", "llm.replica", "chat.models", "llm.apiProvider", "llm.usageType"}
              for w in sample), "Invalid observer metadata projection")
        if inspect:
            inspect(api, run, gate)
        check(not any(value in (work / "server.log").read_text() for value in keys.values()), "Secrets in logs")
    proof.update(passed=True, stage="complete")
    return proof


def scenario(args, work, runtime, consumers, supplier, mixed, inspect=None, *, proof=None):
    work.mkdir(mode=0o700)
    if proof is None:
        proof = {"redis": {}, "stage": "setup"}
    keys = {k: secrets.token_hex(24) for k in ("left", "right", "input", "native", "session")}
    targets = [(A, 2), (B, 3)] if mixed else [(A, 4), (B, 6), (C, 2), (FIXTURE_MODEL, 1)]
    settings = Namespace(**vars(args), model_targets=targets, provider_affinity=mixed,
                         local_only=not mixed, model_aliases={A: ["claude-sonnet-5"]})
    origins = {"left": Origin([A, B]), "right": Origin([B] if mixed else [B, C])}
    host_key = "runtime-main"
    fixtures = {}
    execute_native = None

    with ExitStack() as stack:
        def configure(gate):
            nonlocal execute_native
            providers = {}
            for name, count in (("left", 2 if mixed else 4), ("right", 2), ("native", 1)):
                if mixed and name != "left":
                    continue
                origin = origins.get(name)
                if name == "right":
                    endpoint, fixtures[name] = stack.enter_context(upstream(None, capacity=origin))
                    providers[name] = dict(endpoint=endpoint, models=origin.models, maxParallel=count)
                    continue
                if name == "native":
                    endpoint, execute_native = stack.enter_context(native_origin(
                        args, work, gate, "builtin", keys["input"], keys[name], proof))
                else:
                    endpoint, fixtures[name] = stack.enter_context(upstream(gate, keys[name], capacity=origin))
                path = work / (name + ".key")
                path.write_text(keys[name])
                path.chmod(0o600)
                providers[name] = dict(endpoint=endpoint, authentication="bearer", apiKeyFile=path.name,
                                       models=origin.models if origin else [FIXTURE_MODEL], maxParallel=count)
            file = work / "builtin.json"
            file.write_text(json.dumps(dict(hostKey=host_key, providers=providers)))
            return file

        api, run, witness, gate, _ = stack.enter_context(
            standard_runtime(settings, work, keys, proof, runtime, built_in=configure))
        user = consumers(api, run, witness)
        run.check_access(user, proof)
        check(not api.http(run.url, "/api/v1/projects/chat/tasks")["tasks"]
              and not any(fixtures.values()), "Startup issued an inference")
        proof["stage"] = "identity"
        expected = {("left", str(n)) for n in range(1, 3 if mixed else 5)}
        if not mixed:
            expected.update({("right", "1"), ("right", "2"), ("native", "1")})

        def inventory():
            rows = [w for w in run.workers("chat-workers") if w["endpointManagerId"] == "system-builtin"]
            found = {}
            for row in rows:
                p = row["workerProperties"]
                if p.get("llm.hostKey") != host_key:
                    continue
                name = p["llm.providerId"]
                models = origins[name].models if name in origins else [FIXTURE_MODEL]
                check(json.loads(p["chat.models"]) == models, "Unexpected local capability")
                found[(name, p["llm.replica"])] = row["workerId"]
            return found if set(found) == expected and len(set(found.values())) == len(rows) == len(expected) else {}

        run.wait_for(inventory, 15, "complete built-in roster")
        roster = inventory()
        ids = {key: [roster[pair] for pair in sorted(roster) if pair[0] == key] for key in origins}
        local = list(roster.values())
        check(set(run.observe("/endpoint-managers/system-builtin/workers:network-observe", local).values()) ==
              {"unknown"}, "Local routes reported a network connection")
        if mixed:
            token = supplier(api, run, witness)
            host = CandidateHost(work, args.candidate_host, gate, token, {}, {}, api, run)
            stack.callback(host.stop)
            endpoint, _ = stack.enter_context(upstream(gate, keys["right"], capacity=origins["right"]))
            (host.dir / "remote.key").write_text(keys["right"])
            host.config.update(hostKey="external", providers={"left": dict(endpoint=endpoint, authentication="bearer",
                               apiKeyFile="remote.key", models=[B], maxParallel=1)})
            host.aliases = {"left": ("remote",)}
            host.start_host(preserve=False)
            ids["right"] = [host.connected(("remote",))["remote"]]
            proof["hostJarSha256"] = json.loads((args.candidate_host / "manifest.json").read_text())["sha256"]["llm-worker.jar"]
        else:
            proof["stage"] = "native"
            execute_native(worker=roster[("native", "1")], api=api, consumer=user)
        sdk = stack.enter_context(client(run.url, api.key))
        check([m.id for m in sdk.models.list(limit=1000).data] ==
              [A, "claude-sonnet-5", *(k for k, _ in targets[1:])], "Model discovery")
        check_capacity(run, api, sdk, keys, ids, origins, mixed, proof)
        if not mixed:
            proof["stage"] = "private-body"
            verify_input_limit(run, gate, keys["input"], origins["left"], ids["left"])
            proof["inputLimit"] = run.input_limit
            path = work / "builtin.json"
            config = json.loads(path.read_text())
            for count in (2, 4):
                proof["stage"] = f"stopped-resize-{count}"
                check(all(o.active == 0 for o in origins.values()), "Origin still active")
                config["providers"]["left"]["maxParallel"] = count
                run.replace_stopped_config(lambda: path.write_text(json.dumps(config)))
                check(not api.http(run.url, "/api/v1/llm/usage")["recent"], "Usage survived restart")
                check(roster == inventory(), "Lost stable registrations")
                expected_ids = set(ids["left"][:count])
                def eligible():
                    states = run.observe("/worker-groups/chat-workers/workers:scheduling-observe", local)
                    proof["resizeObservation"] = {
                        name: [states.get(worker) for worker in ids[name]] for name in ("left", "right")}
                    return ({i for i in ids["left"] if states.get(i) == "hot-score-overdue"} == expected_ids
                            and all(states.get(i) in ("cold", "recovery") for i in ids["left"][count:])
                            and all(states.get(i) == "hot-score-overdue" for i in ids["right"]))
                run.wait_for(eligible, 25, "eligibility of the current deployment only")
                proof.pop("resizeObservation")
                proof["stage"] = f"stopped-capacity-{count}"
                with client(run.url, api.key) as fresh:
                    saturate(fresh, keys, origins, A, expected_ids)
                    saturate(fresh, keys, origins, C, set(ids["right"]))
            proof["deploymentCapacity"] = [4, 2, 4]
        if inspect:
            inspect(api, run, gate)
        if mixed:
            host.stop_and_observe({"remote": ids["right"][0]})
            with client(run.url, user) as fresh:
                saturate(fresh, keys, origins, A, set(ids["left"]))
            proof["independentExit"] = True
        check(roster == inventory(), "Maintenance changed the installed Worker roster")
        check(len(api.http(run.url, "/api/v1/projects/chat/tasks")["tasks"]) == 1, "Multiple inference channels")
        check(not any(value in (work / "server.log").read_text() for value in (*keys.values(), user, api.key)),
              "Runtime disclosed private inputs")
    proof.update(passed=True, stage="complete")
    return proof


def verify_long_channels(run, gate, api, user, routes, origins, ids, marker):
    """The same maximum-size attachment reaches the two exclusive routes once, byte-verified."""
    path = "/api/v1/llm/v1/messages"
    headers = {"Content-Type": "application/json", "anthropic-version": "2023-06-01",
               "User-Agent": "claude-cli/1", "x-claude-code-session-id": uuid4().hex}
    # Expect allows the gateway to refuse the oversized entity before the upload starts.
    code, data, response = gate.request("localhost", "POST", path, user, headers={
        **headers, "Expect": "100-continue", "Content-Length": str(run.input_limit + 1)})
    check(code == 413 and json.loads(data)["error"]["type"] == "request_too_large"
          and "x-xa-message-id" not in {k.lower() for k in response}, "Oversize gateway boundary")
    results = {}
    for model, channel in ((B, "direct"), (C, "gateway")):
        prompt = marker + uuid4().hex
        body = dict(model=model, max_tokens=32, stream=channel == "gateway", messages=[
            dict(role="user", content=[dict(type="image", source=dict(type="base64", media_type="image/png", data=""))]),
            dict(role="assistant", content="Read completed"), dict(role="user", content=prompt)])
        raw = json.dumps(body, separators=(",", ":")).encode()
        raw = raw.replace(b'"data":""', b'"data":"' + b"A" * (run.input_limit - len(raw)) + b'"')
        check(len(raw) == run.input_limit, "Long request fixture size")
        expected = sha256(raw.replace(json.dumps(model).encode(), json.dumps(routes[channel][model]).encode(), 1))
        status, data, response = gate.request("localhost", "POST", path, user, headers=headers, body=raw)
        meta = {k.lower(): v for k, v in response.items()}
        check(status == 200 and (b"message_stop" in data if body["stream"] else json.loads(data)["stop_reason"] == "end_turn"),
              f"Large {channel} input returned HTTP {status}")
        instance = channel + "-01"
        check(ids[meta["x-xa-worker-id"]] == instance and
              origins[instance].calls[prompt].digest == expected.digest(), "Large input changed or misrouted")
        mid = meta["x-xa-message-id"]
        def complete():
            entries = api.http(run.url, "/api/v1/llm/usage?messageId=" + mid, key=user)["recent"]
            return len(entries) == 1 and entries[0]["messageId"] == mid and entries[0]["receiptVerified"] and (
                entries[0]["terminalWritten"] and entries[0]["inputBytes"] == len(raw))
        run.wait_for(complete, 10, "Large input receipt and Usage")
        results[channel] = dict(bytes=len(raw), streaming=body["stream"], digestMatched=True, receipt=True)
    return results


def verify_input_limit(run, gate, marker, origin, workers):
    prompt = marker + uuid4().hex
    body = dict(model=A, max_tokens=32, messages=[
        dict(role="user", content="工具输入 😀"),
        dict(role="assistant", content=[dict(type="tool_use", id="tool_1", name="read", input={})]),
        dict(role="user", content=[dict(type="tool_result", tool_use_id="tool_1", content="PAD")]),
        dict(role="user", content=prompt)])
    raw = json.dumps(body, separators=(",", ":"), ensure_ascii=False).encode()
    count = run.input_limit - len(raw) + 3
    raw = raw.replace(b"PAD", b'\\"' * (count // 2) + b"x" * (count % 2))
    check(len(raw) == run.input_limit, "Tool result fixture size")
    for payload, expected in [(raw, 200), (raw + b" ", 413)]:
        code, response, headers = gate.request("localhost", "POST", "/api/v1/llm/v1/messages", run.consumer_key,
                                              headers={"Content-Type": "application/json", "anthropic-version": "2023-06-01"},
                                              body=payload)
        check(code == expected, "Input budget changed")
        if expected == 200:
            check({k.lower(): v for k, v in headers.items()}["x-xa-worker-id"] in workers
                  and origin.calls[prompt].digest == sha256(raw).digest(), "Large input changed in transit")
        else:
            error = json.loads(response)["error"]
            check(error["type"] == "request_too_large" and str(run.input_limit) in error["message"]
                  and "x-xa-message-id" not in {k.lower() for k in headers}, "Runtime 413 size or submission")
    check(not origin.unexpected, "Oversized input reached origin")


@contextmanager
def hold(sdk, keys, origins, model, expected, *, session=None, kind="independent", wire=None):
    prompt = keys["input"] + uuid4().hex + "-hold"
    with sdk.messages.create(model=model, messages=[dict(role="user", content=prompt)], max_tokens=32,
                             stream=True, extra_headers={"X-XA-Session-Id": session} if session else {}) as stream:
        headers = stream.response.headers
        worker = headers["x-xa-worker-id"]
        check(worker in expected and headers["x-xa-selection"] == kind, f"Unexpected {kind} binding")
        events = iter(stream)
        check(next(events).type == "message_start" and any(
            e.type == "content_block_delta" and e.delta.text == "首段" for e in events), "Missing early prefix")
        slot, = [origin.calls[prompt] for origin in origins.values() if prompt in origin.calls]
        if wire:
            origin, model = wire[worker]
            check(origin.calls.get(prompt) is slot, "Worker used a different instance key")
        check(not slot.ended.is_set() and slot.model == model, "Wrong or completed upstream")
        try:
            yield worker, headers["x-xa-message-id"], kind
        finally:
            slot.release.set()
            tail = list(events)
            check(tail and tail[-1].type == "message_stop" and slot.ended.wait(5)
                  and slot.outcome == "complete", "Missing native terminal")


def saturate(sdk, keys, origins, model, expected):
    with ExitStack() as stack:
        live = [stack.enter_context(hold(sdk, keys, origins, model, expected)) for _ in expected]
        check({w for w, _, _ in live} == expected, "Concurrent work missed or repeated a Worker")
        return live


def check_capacity(run, api, sdk, keys, ids, origins, mixed, proof):
    left, right = set(ids["left"]), set(ids["right"])
    proof["stage"] = "overlap"
    turns = saturate(sdk, keys, origins, B, left | right)
    turns.extend(saturate(sdk, keys, origins, A, left))
    if mixed:
        # Hold real requests to force the first choice. Keep one call active while the pool refills.
        sid, other = keys["session"], uuid4().hex

        @contextmanager
        def turn(allowed, session=None, kind="independent", model=B):
            with hold(sdk, keys, origins, model, allowed, session=session, kind=kind) as row:
                turns.append(row)
                yield row[0]

        proof["stage"] = "bidirectional-borrow"
        with turn(left, model=A), turn(left, model=A):
            with turn(right, sid, "initial"):
                pass
        with turn(left, model=A) as anchor:
            ready(run, api, right | (left - {anchor}))
            with turn(right, sid, "reused"):
                with turn(left, other, "initial"):
                    pass
                ready(run, api, left - {anchor})
                with turn(left, sid, "borrowed"):
                    pass
        with turn(left, model=A), turn(left, model=A):
            ready(run, api, right)
            with turn(right, other, "borrowed"):
                pass
        with turn(left, model=A) as anchor:
            ready(run, api, right | (left - {anchor}))
            with turn(right, sid, "reused"), turn(left, other, "reused"):
                pass
    else:
        turns.extend(saturate(sdk, keys, origins, C, right))
    check(all(o.peak == len(ids[k]) and o.active == 0 and not o.unexpected for k, o in origins.items())
          and sum(len(o.calls) for o in origins.values()) == len(turns), "Capacity or replay mismatch")
    path = "/api/v1/llm/usage"
    run.wait_for(lambda: api.http(run.url, path)["summary"]["active"] == 0, 10, "Usage settlement")
    rows = {r["messageId"]: r for r in api.http(run.url, path)["recent"] if r.get("messageId")}
    for wid, mid, kind in turns:
        row = rows[mid]
        check(row["workerId"] == wid and row["selection"] == kind and row["receiptVerified"]
              and row["terminalWritten"] and row["outcome"] == "completed"
              and row["tokens"]["output"] == 1 and row["tokens"]["input"] == 2, "Incomplete Usage")
        if mixed:
            check(row["provider"] == ("runtime-main/left" if wid in left else "external/left"), "Host identity")
    proof.update(usageReceipts=len(turns), peakByProvider={k: o.peak for k, o in origins.items()},
                 borrowed=sum(k == "borrowed" for _, _, k in turns))
