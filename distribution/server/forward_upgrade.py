"""A previous immutable ZIP and a clean target client. Only the harness uses checkout code."""

from __future__ import annotations

from decimal import Decimal

import argparse
import hashlib
import json
import os
from pathlib import Path
import signal
import subprocess
import tempfile
import sys
import time
from uuid import uuid4
from zipfile import ZipFile

from deployment_proof import exercise, unpack, write
from verify_upgrade import verify_history


def identity(archive, expected):
    with archive.open("rb") as source:
        sha = hashlib.file_digest(source, "sha256").hexdigest()
    if sha != expected:
        raise ValueError("Wrong input ZIP")
    with ZipFile(archive) as z:
        (path,) = [n for n in z.namelist() if n.count("/") == 1 and n.endswith("/manifest.json")]
        manifest = json.loads(z.read(path))
    return dict(version=manifest["version"], commit=manifest["gitCommit"], sha256=sha)


def interrupt_after_json(d, pg, pid, cmd, env):
    """Delay ONLY the proof database's Usage insert, then kill our own installer after HTTPS delivery."""
    path = d / "etc/deployment-operation.json"
    with subprocess.Popen(
        cmd, cwd=env["HOME"], env=env, stdout=subprocess.PIPE, stderr=subprocess.PIPE
    ) as client:
        end = time.monotonic() + 180

        def until(condition):
            while time.monotonic() < end and client.poll() is None:
                if path.is_file():
                    record = json.loads(path.read_bytes())
                    if condition(record):
                        return record
                time.sleep(0.025)
            if client.poll() is not None:
                report = json.loads(client.stdout.read())
                print(
                    "Cut not reached",
                    report.get("code"),
                    report.get("nextAction"),
                    report.get("actual"),
                    flush=True,
                )
            raise AssertionError("Expected operation state was not reached")

        until(lambda r: r["stage"] == "Verify")
        # Connection close rolls back the read-only lock transaction. No business rows are edited.
        session = [
            *pg.prefix,
            pg.bin / "psql",
            "-XAtq",
            "-h",
            pg.root,
            "-p",
            str(pg.port),
            "-U",
            "postgres",
            "-d",
            pg.name,
            "-v",
            "ON_ERROR_STOP=1",
        ]
        with subprocess.Popen(
            session, cwd=pg.root, text=True, stdin=subprocess.PIPE, stdout=subprocess.PIPE
        ) as lock:
            lock.stdin.write(
                "BEGIN; SET LOCAL idle_in_transaction_session_timeout='45s'; "
                "LOCK TABLE llm.usage_calls IN SHARE MODE; SELECT 1;\n"
            )
            lock.stdin.flush()
            assert lock.stdout.readline().strip() == "1"
            record = until(
                lambda r: r.get("memberJourney", {}).get("calls", {}).get("json", {}).get("messageId")
            )
            calls = record["memberJourney"]["calls"]
            assert list(calls) == ["json"] and calls["json"]["status"] == "sent_or_unknown"
            worker = int(pid("xa-mass-deploy"))
            assert worker > 1
            argv = Path(f"/proc/{worker}/cmdline").read_bytes().split(b"\0")
            assert os.fsencode(cmd[0]) in argv and os.fsencode(cmd[5]) in argv
            os.kill(worker, signal.SIGKILL)
        assert client.wait(timeout=30) == 3
    print("PASS interrupted after first real delivery, before receipt confirmation", flush=True)
    return record


def handoff(args, d, package, conf, record):
    # Handoff contains no account secret or proof procedure. The receiving process needs only the target.
    inbox = args.handoff
    inbox.mkdir(mode=0o700, exist_ok=False)
    archive = d / args.target.name
    archive.write_bytes(args.target.read_bytes())
    write(
        inbox / "target.json",
        json.dumps(
            dict(
                pid=os.getpid(),
                package=str(package),
                archive=str(archive),
                sha256=args.target_sha256,
                config=str(conf),
                version=args.destination["version"],
            )
        ),
    )
    print("Independent operator can enter the isolated target", flush=True)
    end = time.monotonic() + 1800
    while not (inbox / "done").exists():
        assert time.monotonic() < end, "No independent operator result in 30 minutes"
        time.sleep(0.5)
    assert not (d / "etc/deployment-operation.json").exists()
    installed = json.loads((d / "etc/deployment.json").read_bytes())
    if record:
        assert record["operationId"] == installed["operationId"]
        assert record["recoveryPoint"] == installed["recoveryPoint"]
        assert (
            record["memberJourney"]["calls"]["json"]["messageId"]
            == installed["memberJourney"]["calls"]["json"]["messageId"]
        )
    return installed


def upgrade(args, stack, d, pg, old, host, admin, config, conf, cli, http, pid):
    sys.path.insert(0, str(Path(__file__).resolve().parents[2] / "xa-llm/acceptance"))
    from deployment_calls import approve_and_exercise

    previous_roles = tuple(map(int, args.origin["version"].split("."))) < (5, 6, 0)
    ordinary = "operator" if previous_roles else "member"
    # The source installer owns schema and bootstrap. Its API cannot create a historical
    # customer-reader role, so include the two valid legacy templates in its private seed.
    examples = old / "examples/batch-checks"
    config["runtime"].update(
        {
            "groups-file": str(examples / "worker-groups.json"),
            "host-config": str(examples / "batch-checks-runtime.yaml"),
        }
    )
    config["applications"].update(
        {
            "llm": {"enabled": True, "remote-supply": True, "remote-management": True},
            "batch-checks": {"enabled": True},
        }
    )
    config["initialization"]["batch-seed"] = str(examples / "batch-checks-configuration.json")
    write(conf, json.dumps(config))
    if not args.legacy_prices:
        # A declared local price reference makes pre-upgrade spent Key and wallet values nonzero.
        reference = d / "fixture.catalog"
        rates = dict(input="1", output="5", cacheRead="1", cacheWrite="2")
        offer = dict(provider="general", upstream="flash", conditional=False, rates=rates)
        reference.write_text(
            json.dumps(
                dict(
                    format=1,
                    date="2026-12-23",
                    labs=[],
                    providers={},
                    models={
                        "general/flash-1214": dict(name="Flash", context=65536, images=True, prices=[offer])
                    },
                )
            )
        )
        reference.chmod(0o644)
        overlay = (examples / "batch-checks-runtime.yaml").read_text()
        assert "    scenarios:\n" in overlay
        if previous_roles:
            overlay = overlay.replace("    scenarios:\n",
                """    users:
      role-permission-grants-json: '{"operator":["runtime.view"]}'
    scenarios:
""")
        config["runtime"]["host-config"] = write(
            d / "host.yaml",
            overlay.replace(
                "    scenarios:\n",
                "    scenarios:\n      llm:\n        reference-file: " + str(reference) + "\n",
            ),
        )
        write(conf, json.dumps(config))
    target = d / "packages"
    target.mkdir()
    package = unpack(args.target, target)

    def run(*flags, code=0):
        # Each invocation has a new current directory, an empty HOME and no checkout or CI variables.
        with tempfile.TemporaryDirectory(dir=d) as cwd:
            cmd = [
                package / "xa-mass",
                "deploy",
                "--version",
                "v" + args.destination["version"],
                "--config",
                conf,
                *flags,
            ]
            env = {"PATH": "/usr/sbin:/usr/bin:/sbin:/bin", "HOME": cwd, "LC_ALL": "C.UTF-8"}
            if args.cut_after_json and "--inputs" in flags:
                return interrupt_after_json(d, pg, pid, cmd, env)
            r = subprocess.run(cmd, cwd=cwd, capture_output=True, timeout=300, env=env)
        result = json.loads(r.stdout)
        assert admin.encode() not in r.stdout + r.stderr
        if not args.legacy_prices:
            assert kept["token"].encode() not in r.stdout + r.stderr
        if r.returncode != code:
            print(
                "Failed at",
                result.get("stage"),
                result.get("code"),
                result.get("nextAction"),
                result.get("actual"),
                result.get("acceptance", {}).get("cleanup"),
                flush=True,
            )
            if result.get("code") == "CALL_RESPONSE":
                lines = http("llm/usage/history?scope=global&user=smoke&limit=2")["rows"]
                for row in lines:
                    print(
                        "Failed delivery",
                        {
                            k: row["call"].get(k)
                            for k in (
                                "model",
                                "reason",
                                "outcome",
                                "gatewayStatus",
                                "upstreamStatus",
                                "submitted",
                                "duration",
                            )
                        },
                        flush=True,
                    )
            raise AssertionError(f"Unexpected client exit {r.returncode}, expected {code}")
        return result

    if args.legacy_prices:
        config["applications"].pop("llm")
        write(conf, json.dumps(config))
        assert cli()[0]["code"] == "ACCEPTED"
        old_pid = pid()
        dry = run("--dry-run")
        assert dry["databaseAction"] == "migrate" and dry["requiredInputs"] == ["batchChecks.pricesPoints"]
        assert run(code=3)["code"] == "DECISIONS_REQUIRED" and pid() == old_pid
        assert http("me", admin, source="127.0.0.2")["userId"] == "1000"
        doc = dry["inputTemplate"]
        assert doc["batchChecks"]["pricesPoints"] == {"android-md5-prefix": None}
        doc["batchChecks"]["pricesPoints"]["android-md5-prefix"] = "0.000003"
        result = run("--inputs", write(d / "prices.json", json.dumps(doc)))
        assert result["traffic"] == "open" and result["pricesPoints"] == {"android-md5-prefix": "0.000003"}
        assert http("batch-checks/catalog")["checks"][0]["unitPricePoints"] == "0.000003"
        task = http(
            "batch-checks/tasks",
            data=dict(requestId=str(uuid4()), checkId="android-md5-prefix"),
            expected=201,
        )
        path = "batch-checks/tasks/" + task["taskId"]
        http(path + "/seeds:import", data=b"synthetic\n", extra={"Content-Type": "text/plain"})
        assert http(path + "/credits")["amountPoints"] == "0.000003"
        after = pid()
        assert run()["code"] == "NO_CHANGE" and pid() == after
        assert pg.sql("SELECT count(*) FROM batch_checks.legacy_configuration").strip() == "1"
        assert pg.sql("SELECT count(*) FROM platform.credit_adjustments").strip() == "0"
        print("PASS real V9 old points, saved and live points through HTTPS, quoted task, no grants", flush=True)
        return dict(passed=True, legacyPrices=True, source=args.origin, target=args.destination)

    initial_file = Path(config["initialization"]["administrator-seed"])
    seed = json.loads(initial_file.read_bytes())
    for role, grants, home in (
        ("agent-reader", ["chat.customers.view"], "/llm/customers"),
        ("member-issuer", ["chat.use", "chat.members.create"], "/llm/"),
    ):
        assert all(r["id"] != role for r in seed["roles"])
        seed["roles"].append(dict(id=role, label=role, permissions=grants,
                                  taskScope="own", projectScope="assigned", home=home))
    write(initial_file, json.dumps(seed))
    first, _ = cli(code=2)
    assert first["stage"] == "Verify", first["code"]
    # The verified source ZIP owns its own onboarding contract. Never apply the
    # target format to an in-progress installation by the historical deployer.
    def previous_calls(read, login, opts, authorization):
        from inspect import signature
        import runpy
        sender = runpy.run_path(str(old / "tools" / "member_calls.py"))["send"]
        if "entry" in signature(sender).parameters:
            return [sender(read, entry, "flash", login=login, stream=True, **opts)
                    for entry in ("native", "playground")]
        return [sender(read, "flash", authorization=authorization, stream=mode, **opts)
                for mode in (False, True)]

    approve_and_exercise(d, host, stack, http, admin, browser_check=False, source_client=previous_calls)
    proposed, _ = cli(code=2)
    assert proposed["code"] == "CONFIRM_CALLS", proposed["code"]
    accepted, _ = cli("--accept-calls", proposed["actual"]["confirmation"])
    assert accepted["traffic"] == "open"
    old_calls = json.loads((d/"etc/deployment.json").read_bytes())["acceptance"]["callIds"]
    print("PASS previous ZIP, two Java Hosts and real TLS receipts", flush=True)

    for user, role, projects in (
        ("reseller", "agent", ["chat"]),
        ("issuer", "member-issuer", ["chat"]),
        ("reader", "agent-reader", ["chat"]),
        ("mixed", ordinary, ["chat", "batch-checks"]),
        ("blocked", ordinary, []),
        ("modelonly", ordinary, ["chat"]),
        ("pending", ordinary, []),
        ("smoke", "member", ["chat"]),
        ("tester", ordinary, ["batch-checks"]),
    ):
        http("users", data=dict(userId=user, displayName=user, role=role, projectIds=projects))
    original_keys = {}
    for uid in ("reseller", "issuer", "reader", "blocked", "tester", "mixed", "modelonly", "pending"):
        key = http(f"users/{uid}/access-key", data={})["accessKey"]
        original_keys[uid] = key
        if uid == "blocked":
            revoked = key
            http("users/blocked/enabled", data={"enabled": False})
        elif uid == "tester":
            tester = key
    def stop_fixture():
        subprocess.run(["systemctl", "stop", d.name], check=True, timeout=150)
        assert pg.sql("SELECT run_id IS NULL FROM platform.deployment").strip() == "t"

    def old_compatibility(compatible):
        manifest = json.loads((old / "manifest.json").read_bytes())
        result = subprocess.run(["java", "-jar", old / manifest["serverJar"], "db", "compatible"],
                                capture_output=True, timeout=100, env={**os.environ, **pg.environment(pg.name, "migrator")})
        if compatible:
            assert result.returncode == 0, "The previous binary did not recognize its own stopped database"
        else:
            assert result.returncode != 0 and b"Unconfirmed or incompatible deployment schema" in result.stderr, (
                "The previous binary did not reject the new minimum Runtime contract")

    def start_fixture(*, before_paid_fixture=False):
        subprocess.run(["systemctl", "start", d.name], check=True, timeout=150)
        end = time.monotonic() + 100
        observed_hold = False
        while True:
            try:
                if http("me")["userId"] == "1000":
                    # Registration survives a restart. Check live connections before the next single-use call.
                    workers = http("runtime-view/worker-groups/chat-workers/workers:preview", data=1000)["workers"]
                    ids = [w["workerId"] for w in workers if w["endpointManagerId"] == "runtime-websocket"]
                    if len(ids) == 16:
                        states = http("runtime-view/endpoint-managers/runtime-websocket/workers:network-observe",
                                      data=ids)["statesByWorkerId"]
                        if len(states) == 16 and set(states) == set(ids) and all(v == "connected" for v in states.values()):
                            if not before_paid_fixture:
                                return
                            # A connected Worker can still be held by the previous lease.
                            # Observe the same isolated sample as the Usage restart proof.
                            # Only the original, single-use request proves actual delivery.
                            scores = http("runtime-view/worker-groups/chat-workers/workers:scheduling-observe",
                                          data=ids)["statesByWorkerId"]
                            if set(scores) == set(ids) and all(v == "hot-score-overdue" for v in scores.values()):
                                print("PASS reconnected source sample past its HOT deadlines", flush=True)
                                return
                            if not observed_hold:
                                print("WAIT source Workers connected, awaiting scheduling recovery",
                                      sum(v == "held-hot" for v in scores.values()), flush=True)
                                observed_hold = True
            except (AssertionError, OSError):
                pass
            assert time.monotonic() < end, "Fixture did not recover its authenticated Runtime and Workers"
            time.sleep(1)

    # There is no outbound network in this isolated release test. Seed only synthetic
    # bindings at rest, then use the original Runtime's own directory as the baseline.
    stop_fixture()
    old_compatibility(True)
    previous_contract = int(pg.sql("SELECT minimum_runtime_contract FROM platform.deployment").strip())
    pg.sql("""INSERT INTO platform.external_identities VALUES
              ('github','fixture-subject','mixed',123,'Legacy GitHub'),
              ('google','fixture-google','modelonly',124,'Legacy Google')""")
    start_fixture(before_paid_fixture=True)
    groups = http("llm/consumption/groups")
    policy = dict(
        revision=groups["revision"],
        definitionRevision=groups["definitionRevision"],
        group=dict(
            id="paid",
            name="Paid",
            revision=0,
            enabled=True,
            chargeCredits=True,
            userConcurrency=4,
            description="",
            recommended=False,
            defaults={"general": "remote-a"},
            channels={"remote-a": dict(scope="all", multiplier="0.3")},
        ),
    )
    review = http("llm/consumption/groups/review", data=policy)
    http("llm/consumption/groups", data=dict(policy, confirmation=review["confirmation"]))
    option = next(row for row in http("llm/members/groups") if row["id"] == "paid")
    login = http(
        "llm/members",
        data=dict(
            userId="customer",
            displayName="Customer",
            groupId="paid",
            authorization=option["authorization"],
            agentId="reseller",
        ),
        expected=201,
    )["accessKey"]

    legacy_usd = previous_contract < 13
    unit_suffix = "Usd" if legacy_usd else "Points"
    amount_field = "amount" + unit_suffix
    unit_price_field = "unitPrice" + unit_suffix
    expected_amount_field = "expectedAmount" + unit_suffix

    def issue(name):
        auth = http("llm/consumption", login)["authorization"]
        return http(
            "llm/keys",
            login,
            dict(
                name=name,
                authorization=auth,
                assignments={"general": "remote-a"},
                **{"dailyLimit" + unit_suffix: "2", "totalLimit" + unit_suffix: "10"},
                maxConcurrency=2,
            ),
        )

    kept, dropped = issue("Retained"), issue("Revoked")
    http("llm/keys/" + dropped["key"]["keyId"] + "/revoke", login, dict(revision=1), expected=204)
    http(
        "credits/accounts/customer/adjustments",
        data=dict(kind="grant", requestId=str(uuid4()), **{amount_field: "1"}, reason="isolated paid usage fixture"),
    )
    mid = http(
        "llm/v1/messages",
        kept["token"],
        dict(
            model="flash",
            stream=True,
            max_tokens=16,
            messages=[dict(role="user", content="paid usage fixture")],
        ),
        stream=True,
    )

    def original_usage():
        return http("llm/usage/history?scope=global&messageId=" + mid)["rows"]

    until = time.monotonic() + 10
    while not original_usage():
        assert time.monotonic() < until
        time.sleep(0.1)
    http(
        "credits/accounts/tester/adjustments",
        data=dict(kind="grant", requestId=str(uuid4()), **{amount_field: "1"}, reason="isolated upgrade fixture"),
    )
    task = http(
        "batch-checks/tasks", tester, dict(requestId=str(uuid4()), checkId="android-md5-prefix"), expected=201
    )
    task_id = task["taskId"]
    route = "batch-checks/tasks/" + task_id
    http(route + "/seeds:import", tester, b"synthetic\n", extra={"Content-Type": "text/plain"})
    quote = http(route + "/credits", tester)
    debit = str(uuid4())
    paid = http(
        "tasks/" + task_id + "/approve",
        tester,
        dict(
            expectedItemCount=quote["itemCount"],
            credits=dict(
                requestId=debit,
                expectedSeedCount=quote["seedCount"],
                **{expected_amount_field: quote[amount_field]},
            ),
        ),
    )
    assert paid["status"] == "applied"
    # A second finite Task straddles the wire change. Its Redis metadata must still
    # authorize its original quote, without modifying the already charged task.
    waiting = http("batch-checks/tasks", tester,
                   dict(requestId=str(uuid4()), checkId="android-md5-prefix"), expected=201)["taskId"]
    waiting_route = "batch-checks/tasks/" + waiting
    http(waiting_route + "/seeds:import", tester, b"before-upgrade\n", extra={"Content-Type": "text/plain"})
    old_quote = http(waiting_route + "/credits", tester)
    assert old_quote[amount_field] == "0.000001"

    def pool():
        data = http(
            "runtime-view/worker-groups/chat-workers/pools:observe",
            data=dict(poolName="chat-model-target", bucketLimit=50, sampleLimit=1),
        )
        return [(b["dimensions"], b["readyEntries"], b["deferredEntries"]) for b in data["buckets"]]

    # Translate the source package's wire names only. Compare every value at its original precision.
    def point_fields(value):
        if isinstance(value, list):
            return [point_fields(row) for row in value]
        if isinstance(value, dict):
            return {(name[:-3]+"Points" if name.endswith("Usd") else name):point_fields(v)
                    for name,v in value.items()}
        return value

    def business_state(*, source=False):
        def read(*args, **kwargs):
            data=http(*args, **kwargs)
            return point_fields(data) if source and previous_contract<13 else data
        http("me", revoked, expected=401)
        http("llm/v1/models", dropped["token"], expected=401)
        assert http("me", login)["userId"] == "customer"
        active = read("llm/keys", login)
        assert active[0]["keyId"] == kept["key"]["keyId"] and active[0]["maxConcurrency"] == 2
        assert http("llm/v1/models", kept["token"])["data"]
        policy = http("llm/consumption/groups")
        customer = next(row for row in policy["members"] if row["id"] == "customer")
        grants = {g["id"]: (g["enabled"], g["channels"], g["defaults"], g["chargeCredits"]) for g in policy["groups"]}
        identities = {u["userId"]: ("member" if source and previous_roles and u["role"] == "operator" else u["role"],
                     u["displayName"], u["enabled"], u["hasAccessKey"], sorted(u["projectIds"]), sorted(u["workerGroupIds"]),
                     sorted(u["loginProviders"]), u["allProjects"]) for u in http("users")}
        bindings = pg.sql("""SELECT provider,subject,user_id,linked_at,display_label
                              FROM platform.external_identities ORDER BY provider,subject""")
        key_state = hashlib.sha256(pg.sql(
            "SELECT user_id,access_key_sha256 FROM platform.users ORDER BY user_id").encode()).hexdigest()
        assert identities["mixed"][-2] == ["github"] and identities["modelonly"][-2] == ["google"]
        assert http("me", original_keys["reader"])["role"]["permissions"] == ["chat.customers.view"]
        assert set(http("me", original_keys["issuer"])["role"]["permissions"]) == {"chat.use", "chat.members.create"}
        definitions = http("llm/supply/definitions")
        if source:
            # Map only source fields with an explicit migration. Never normalize the target.
            for model in definitions["actualModels"].values():
                model.setdefault("kind", "chat")
                if previous_contract < 16:
                    # V23 retired this flag. The fixture must already grant ordinary access.
                    was_restricted = model.pop("codingOnly", False)
                    assert was_restricted is False
            if previous_contract < 18:
                for channel in definitions["apiProviders"].values():
                    protocol = channel.pop("protocol", "anthropic_messages")
                    channel["protocols"] = {protocol: {name: channel.pop(name) for name in
                      ("addressMode", "endpoint", "authentication", "modelMapping")}}
        approvals = http("llm/supply/approvals")["approvals"]
        assert customer["agentId"] == "reseller"
        original = read(route + "/credits?requestId=" + debit, tester)
        assert original["transaction"] and original["balancePoints"] == "0.999999"

        (row,) = original_usage()
        if source and previous_contract < 12:
            # V19 adds nullable evidence to the history DTO. Compare every original field
            # and require explicit unknowns on the target, never inferred historical data.
            for name in ("finalOutput", "pricingReason", "postingDay", "agency"):
                row.setdefault(name, None)
        if source and previous_contract < 13:
            row=point_fields(row)
            row["originalValue"]=row.pop("valuePoints", None)
            row["valuePoints"]=None
            row["price"].update(currency="USD")
        debit_amount = Decimal(row["debitedPoints"])
        assert debit_amount > 0 and row["call"]["receiptVerified"]
        assert Decimal(active[0]["spend"]["totalPoints"]) == debit_amount
        assert Decimal(read("credits/accounts/customer")["settledPoints"]) + debit_amount == 1
        return dict(
            customer=customer,
            identities=identities,
            bindings=bindings,
            key_state=key_state,
            grants=grants,
            models=definitions["actualModels"],
            channels=definitions["apiProviders"],
            approvals=sorted(json.dumps(a, sort_keys=True) for a in approvals),
            usage=row,
            total_limit=active[0]["totalLimitPoints"],
            daily_limit=active[0]["dailyLimitPoints"],
            transaction=original["transaction"],
            balance=read("credits/accounts/tester")["settledPoints"],
            checks=read("batch-checks/catalog")["checks"],
            workers=sorted(
                w["workerId"]
                for w in http("runtime-view/worker-groups/chat-workers/workers:preview", data=1000)["workers"]
            ),
        )

    before = business_state(source=True)

    def check_continuity():
        after = business_state()
        changed = [name for name in before if before[name] != after[name]]
        if "usage" in changed:
            old, new = before["usage"], after["usage"]
            fields = {k for k in old.keys() | new.keys() if k not in old or k not in new or old[k] != new[k]}
            raise AssertionError(f"Changed original usage fields after upgrade: {sorted(fields)}")
        assert not changed, f"Changed business state after upgrade: {changed}"

    print("PASS retained and revoked identities, customer, original debit and enrolled Workers", flush=True)

    config["acceptance"].update(
        {
            "member": {"user-id": "smoke", "group": "lab"},
            "llm": {"channel": "remote-a", "json-model": "flash", "sse-model": "pro"},
        }
    )
    write(conf, json.dumps(config))
    old_pid = pid()
    baseline = len((d / "suppliers/responses.log").read_text().splitlines())
    if previous_roles:
        assert "runtime.view" in http("me", tester)["role"]["permissions"]
        host_file = Path(config["runtime"]["host-config"])
        prior_grants = """      role-permission-grants-json: '{"operator":["runtime.view"]}'"""
        original_host = host_file.read_text()
        assert prior_grants in original_host
        host_file.write_text(original_host.replace(prior_grants, "      member-permission-grants-json: '{}'"))
        blocked = run("--dry-run", code=3)
        assert blocked["code"] == "ACCOUNT_CONFLICT" and pid() == old_pid
        assert blocked["actual"]["accounts"] == [
            dict(user=uid, requiredMemberGrants=["runtime.view"]) for uid in ("mixed", "tester")]
        host_file.write_text(original_host.replace(prior_grants,
                            """      member-permission-grants-json: '{"mixed":["runtime.view"],"tester":["runtime.view"]}'"""))
    plan = run("--dry-run")
    assert not plan["ready"] and plan["requiredInputs"] == ["acceptance.authorized"]
    if previous_contract < 18:
        preview = plan["protocolUpgrade"]
        assert (preview["legacyConnected"] == len(before["workers"]) == preview["expectedWorkerCount"]
                and preview["channels"] == preview["protocols"]["anthropic_messages"]
                and preview["expectedGrantChanges"] == 0
                and {"messagesModel", "responsesModel"} <= set(preview["dimensions"]))
    assert run(code=3)["code"] == "DECISIONS_REQUIRED" and old_pid == pid()
    assert http("me", login, source="127.0.0.2")["userId"] == "customer"
    interrupted = None
    if not args.handoff or args.cut_after_json:
        inputs = plan["inputTemplate"]
        inputs["acceptance"]["authorized"] = True
        decisions = write(d / "inputs.json", json.dumps(inputs))
        try:
            result = run("--inputs", decisions)
        except AssertionError:
            print("Candidate coverage at failure", pool(), flush=True)
            raise
        Path(decisions).unlink()
        if args.cut_after_json:
            interrupted = result
            http("me", login, source="127.0.0.2", expected=503)
            if not args.handoff:
                resume = run("--dry-run",code=2)
                assert resume["stage"] == "Verify" and resume["code"] == "RECONCILE_CALLS"
                assert not resume["deployerActive"] and "--inputs" not in resume["nextCommand"]
                assert resume["operationId"] == interrupted["operationId"]
                result = run()
    if args.handoff:
        installed = handoff(args, d, package, conf, interrupted)
        assert installed["target"]["tag"] == "v" + args.destination["version"]
        result = run("--dry-run")
        assert result["code"] == "NO_CHANGE" and installed["operationId"] == result["operationId"]
    else:
        assert result["code"] == "ACCEPTED"
    assert result["traffic"] == "open" and result["runtimePid"] != int(old_pid)
    assert result["acceptance"]["cleanup"] == "done" and len(result["acceptance"]["callIds"]) == 2
    # The installed CLI checks actual HTTP delivery and the committed receipt.
    # Parity of both Usage views is a distribution regression, exercised only here.
    assert set(result["acceptance"]["calls"]) == {"json", "sse"}
    for entry, receipt in result["acceptance"]["calls"].items():
        page = http("llm/usage?scope=global&messageId=" + receipt["messageId"])
        live, = [row for row in page["recent"] if row["messageId"] == receipt["messageId"]]
        stored, = http("llm/usage/history?scope=global&callId=" + receipt["callId"])["rows"]
        assert page["enabled"] and page["scope"] == "global" and live["entrypoint"] == "native"
        assert live["streaming"] is (entry == "sse")
        verify_history(live, stored)
        assert stored["debitStatus"]=="observation_only" and Decimal(stored.get("debitedPoints") or "0") == 0
        assert stored["finalOutput"] is True
    hosts = result["externalHosts"]
    assert hosts["verifiedManagers"] == 2
    assert hosts["before"]["connected"] == hosts["verified"]["connected"] == 16
    assert hosts["before"]["hosts"] == hosts["verified"]["hosts"]
    assert result["continuity"]["databaseBinding"] == "verified"
    assert result["continuity"]["migrationHistory"] == "preserved"
    assert result["continuity"]["verifiedUsageId"] == old_calls[0]
    check_continuity()
    assert not next(u for u in http("users") if u["userId"] == "smoke")["enabled"]
    assert http("me", login, source="127.0.0.2")["userId"] == "customer"
    previous = pid()
    points = set((d / "installed/recovery").iterdir())
    repeat_start = time.monotonic()
    unchanged = run()
    repeat_ms = round((time.monotonic() - repeat_start) * 1000)
    print(
        "PASS deployment phase milliseconds",
        result["operationPhaseMs"],
        "repeat CLI wall ms",
        repeat_ms,
        flush=True,
    )
    assert unchanged["code"] == "NO_CHANGE" and pid() == previous
    if previous_roles:
        member = http("me", tester)
        assert "runtime.view" in member["role"]["permissions"]
        http("users/tester", data=dict(displayName="Vendor", role="supplier", projectIds=[]),
             method="PUT", expected=409)
        assert http("me", tester) == member

        # The same V17 schema must also reject a configuration-only change before stopping.
        installed_host = host_file.read_text()
        try:
            host_file.write_text(installed_host.replace('"tester":["runtime.view"]', '"1000":["runtime.view"]'))
            blocked = run("--dry-run", code=3)
            assert blocked["code"] == "ACCOUNT_CONFLICT" and pid() == previous
            assert [row["user"] for row in blocked["actual"]["accounts"]] == ["1000"]
        finally:
            host_file.write_text(installed_host)
    assert points == {Path(result["recoveryPoint"])} == set((d / "installed/recovery").iterdir())
    assert pg.sql("SELECT count(*) FROM batch_checks.task_charges").strip() == "1"
    assert pg.sql("SELECT count(*) FROM llm.usage_calls").strip() == "5"
    assert len((d / "suppliers/responses.log").read_text().splitlines()) == baseline + 2
    check_continuity()
    assert pg.sql("SELECT minimum_runtime_contract FROM platform.deployment").strip() == "18"
    assert pg.sql("SELECT count(*) FROM platform.credit_calendar").strip() == "1"
    if previous_contract < 12:
        assert pg.sql("SELECT count(*) FROM llm.usage_calls WHERE final_output IS NULL").strip() == "3"
        assert pg.sql("SELECT count(*) FROM llm.usage_calls WHERE final_output").strip() == "2"
        print("PASS V19 keeps pre-cutover evidence unknown and records both new final meters", flush=True)
    if previous_contract < 11:
        assert pg.sql("SELECT count(*) FROM batch_checks.task_charges WHERE posting_day IS NOT NULL").strip() == "0"
        for uid in ("customer","tester"):
            wallet = http("credits/reconciliation/" + uid)
            assert wallet["period"]["partialHistory"]
            amounts = wallet["account"]["amounts"]
            assert amounts["discrepancyDays"] == 0 and amounts["balanceDifferencePoints"] == "0"
            assert amounts["closingPoints"] == http("credits/accounts/" + uid)["settledPoints"]
            assert Decimal(amounts["openingPoints"]) == Decimal(pg.sql(
                "SELECT baseline FROM platform.credit_accounts WHERE user_id='" + uid + "'").strip()).scaleb(-16)
        print("PASS V18 wallet cutover and unchanged historical balances", flush=True)
    stop_fixture()
    old_compatibility(previous_contract >= 18)
    start_fixture()
    check_continuity()
    if previous_contract < 18:
        # The retained release Host really is online and can still serve Messages.
        # Its approved v1 Workers cannot be promoted to a second endpoint by a template edit.
        definitions = http("llm/supply/definitions")
        definition = definitions["apiProviders"]["remote-a"]
        addition = dict(addressMode="host", authentication="bearer", modelMapping={"flash": "responses-flash"})
        draft = dict(operation="update", revision=definitions["revision"], id="remote-a",
                     displayName=definition["displayName"], protocols=dict(definition["protocols"], openai_responses=addition))
        review = http("llm/supply/definitions/channels/review", data=draft)
        assert review["upgradeHosts"] == ["remote-a"] and review["addedByProtocol"] == {"openai_responses": ["flash"]}
        assert review["members"] and review["keys"]
        http("llm/supply/definitions/channels", data=dict(draft, confirmation=review["confirmation"]),expected=409)
        assert http("llm/supply/definitions") == definitions
        print("PASS live legacy Host blocks channel expansion without affecting existing grants", flush=True)
    assert "operator" not in {r["id"] for r in http("roles")}
    for uid, permissions in (("modelonly", ["chat.use"]), ("pending", [])):
        me = http("me", original_keys[uid])
        assert me["userId"] == uid and me["role"]["id"] == "member" and me["role"]["permissions"] == permissions
        http("projects", original_keys[uid], expected=403)
    if previous_roles:
        assert "runtime.view" in http("me", tester)["role"]["permissions"]
        assert {"runtime.view", "chat.use", "batch-checks.tasks"}.issubset(
            http("me", original_keys["mixed"])["role"]["permissions"])
        assert http("batch-checks/catalog", original_keys["mixed"])["checks"]
    # Project changes keep both the login and the application's existing customer history.
    def customer_projects(ids):
        return http("users/customer", data=dict(displayName="Customer", role="member", projectIds=ids), method="PUT")

    assert "chat.use" not in customer_projects(["batch-checks"])["effectivePermissions"]
    assert http("batch-checks/catalog", login)["checks"]
    http("llm/v1/models", kept["token"], expected=403)
    http("projects/chat/enrollments/request", login, dict(userId="customer", displayName="Customer"), expected=409)
    assert customer_projects(["chat"])["effectivePermissions"] == ["chat.use"]
    check_continuity()
    http("users", data=dict(userId="legacy", displayName="Invalid", role="operator", projectIds=[]), expected=400)
    http("users", data=dict(userId="fresh", displayName="Fresh", role="member", projectIds=["batch-checks"]))
    fresh = http("users/fresh/access-key", data={})["accessKey"]
    me = http("me", fresh)
    assert "runtime.view" not in me["role"]["permissions"] and "batch-checks.tasks" in me["role"]["permissions"]
    assert http("batch-checks/catalog", fresh)["checks"]
    assert pg.sql("SELECT count(*) FROM llm.customers WHERE user_id IN ('fresh','modelonly','pending','tester','mixed','reader','issuer')").strip() == "0"
    waiting_quote = http(waiting_route + "/credits",tester)
    assert waiting_quote["amountPoints"] == old_quote[amount_field]
    assert waiting_quote["unitPricePoints"] == old_quote[unit_price_field]
    approved = http("tasks/"+waiting+"/approve",tester,dict(
        expectedItemCount=old_quote["itemCount"], credits=dict(requestId=str(uuid4()),
        expectedSeedCount=old_quote["seedCount"],expectedAmountPoints=old_quote[amount_field])))
    assert approved["status"]=="applied" and http("credits/accounts/tester")["settledPoints"]=="0.999998"
    assert pg.sql("SELECT count(*) FROM batch_checks.task_charges").strip()=="2"
    print("PASS pre-cutover pending quote approved unchanged and prior purchase retained",flush=True)
    print(
        "PASS clean target CLI, preserved PG and Worker identities, two calls, cleanup, NO_CHANGE", flush=True
    )
    return {
        "passed": True,
        "source": args.origin,
        "target": args.destination,
        "calls": 2,
        "noChange": True,
        "recoveryPoints": 1,
        "cleanup": True,
        "assetContinuity": True,
        "connectedBefore": hosts["before"]["connected"],
        "connectedAfter": hosts["verified"]["connected"],
        "managers": hosts["verifiedManagers"],
        "operationPhaseMs": result["operationPhaseMs"],
        "repeatMs": repeat_ms,
        "interrupted": args.cut_after_json,
        "operatorHandoff": bool(args.handoff),
    }


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    for side in ("source", "target"):
        parser.add_argument("--" + side, type=Path, required=True)
        parser.add_argument("--" + side + "-sha256", required=True)
    parser.add_argument("--legacy-prices", action="store_true")
    parser.add_argument(
        "--handoff", type=Path, help="Pause the proof for a separate operator in this namespace"
    )
    parser.add_argument(
        "--cut-after-json", action="store_true", help="Interrupt the test deployer after first delivery"
    )
    parser.add_argument("--source-release", type=Path)
    parser.add_argument("--target-commit")
    parser.add_argument("--producer", type=int)
    parser.add_argument("--host", type=Path, required=True)
    parser.add_argument("--output", type=Path, required=True)
    args = parser.parse_args()
    args.origin = identity(args.source, args.source_sha256)
    args.destination = identity(args.target, args.target_sha256)
    if args.legacy_prices:
        assert not args.handoff and not args.cut_after_json
        assert args.origin["version"] == "5.3.0"
    if args.source_release:
        locked = json.loads(args.source_release.read_bytes())
        assert locked == dict(args.origin, releaseId=locked["releaseId"])
        args.origin = locked
    if args.target_commit:
        assert args.destination["commit"] == args.target_commit
    assert tuple(map(int, args.origin["version"].split("."))) < tuple(
        map(int, args.destination["version"].split("."))
    )
    start = time.monotonic()
    result = exercise(args.source, host=args.host.resolve(), forward=args)
    result.update(schemaVersion=1, producerAttempt=args.producer)
    result["seconds"] = round(time.monotonic() - start, 2)
    args.output.write_text(json.dumps(result, indent=2) + "\n")


if __name__ == "__main__":
    main()
