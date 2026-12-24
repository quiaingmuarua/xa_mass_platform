"""Isolated managed refill proof on the packaged console, two Java Hosts and a synthetic origin."""
from argparse import ArgumentParser, Namespace
from contextlib import ExitStack
import os
from pathlib import Path
import tempfile
import time

from archives import local_receipt, require, verified_runtime
from operator_journey.browser import Workspace, click
from remote_hosts import API, HOSTS, install
from sdk_evidence import client
from simulator_proof import Simulator
from standard_runtime import standard_runtime

POLICY = "/api/v1/pools/chat-model-target/worker-groups/chat-workers/refill-policy"


def verify(args, root):
    args.candidate = local_receipt(args.runtime_zip, root / "candidate.json")
    runtime = verified_runtime(args, root / "runtime")
    work = root / "work"
    work.mkdir()
    (work / "hosts").write_text("127.0.0.1 localhost\n")
    options = Namespace(gateway_fixture=Path("distribution/server").resolve(), redis_image=None,
                        remote_management=True, managed=True, provider_affinity=True)
    catalog = {"enabled": True, "candidate-count": 16, "member-creation-enabled": True}
    markers = {name: "sk-fake-" + name for name in ("pro-a", "pro-b", "max")}
    with ExitStack() as stack:
        sim = Simulator(stack, work)
        api, run, witness, gate, _ = stack.enter_context(standard_runtime(
            options, work, markers, {"redis": {}}, runtime, catalog=catalog))
        install(api, run, witness, gate, sim, work, args.host_jar.resolve(), stack, 12)

        def http(path, body=None, **kw):
            return api.http(run.url, path, body, **kw)

        def ready():
            managers = http(HOSTS)["managers"]
            return len(managers) == 2 and all(
                sum(p["connected"] for p in http(HOSTS + "/observe", dict(
                    **m, operation="DESCRIBE", offset=0))["providers"].values()) == (
                        12 if m["hostKey"] == "remote-a" else 4) for m in managers)

        run.wait_for(ready, 60, "two qualified Hosts")
        member = http(API + "/members", dict(userId="alice", displayName="Alice"), expected=201)["accessKey"]
        witness.add_credentials({"member": member})
        groups = http(API + "/consumption/groups")
        body = dict(revision=groups["revision"], definitionRevision=groups["definitionRevision"],
                    userId="alice", groupId="lab")
        confirmation = http(API + "/consumption/groups/review", body)["confirmation"]
        http(API + "/consumption/groups", dict(**body, confirmation=confirmation))
        auth = http(API + "/consumption", key=member)["authorization"]
        key = http(API + "/keys", dict(name="Refill proof", assignments={"general": "remote-a",
                   "reason": "remote-b"}, authorization=auth), key=member)["token"]
        witness.add_credentials({"memberPersonal": key})
        http(POLICY, key=member, expected=403)
        original = http(POLICY)
        require(original["defaultCount"] == 16 and original["writable"], "Missing managed service")
        ui = Workspace(stack, gate)
        page = ui.login(api.key, console=True)
        page.goto(run.url + "/runtime/workers?view=pools")
        click(page, "应用默认")
        panel = page.get_by_role("dialog", name="补给策略")
        panel.get_by_role("switch", name="启用运营管理").press("Space")
        click(panel, "添加目标")
        row = panel.locator(".rule")
        for i, value in enumerate(("Lab B", "reasoning")):
            row.locator(".el-select").nth(i).click()
            page.get_by_role("option").filter(has_text=value).first.click()

        def save():
            with page.expect_response(lambda r: r.url.endswith(POLICY) and r.request.method == "PUT") as response:
                click(panel, "保存策略")
            require(response.value.status == 200, "Refill update rejected")
            return response.value.json()

        result = save()
        require(not result["active"] and not sim.control()["recent"], "Saving activated idle service")
        require(not http(API + "/configuration?include=lifecycle")["lifecycle"].get("currentTaskId"), "Observer created inference Task")
        http(POLICY, original["policy"], method="PUT", expected=409)

        def turn(model, channel):
            with client(run.url, key) as sdk:
                with sdk.messages.create(model=model, stream=True, max_tokens=32,
                                         messages=[dict(role="user", content="synthetic refill")]) as stream:
                    mid = stream.response.headers["x-xa-message-id"]
                    require(list(stream)[-1].type == "message_stop", "Missing terminal")
            recent = lambda: http(API + "/usage?scope=global&messageId=" + mid)["recent"]
            run.wait_for(recent, 8, "usage")
            (receipt,) = recent()
            require(receipt["receiptVerified"] and receipt["terminalWritten"] and receipt["nativeStop"]
                    and receipt["actualApiProvider"] == channel and receipt["requestedApiProvider"] == channel
                    and receipt["workerId"] and receipt["provider"].startswith(channel + "/")
                    and receipt["model"] == model, "Receipt or qualification mismatch")
            return receipt["taskId"]

        started = time.monotonic()
        task = turn("flash", "remote-a")
        run.wait_for(lambda: http(POLICY)["coverage"]["targets"][1]["ready"] > 0, 10, "model coverage")
        first = time.monotonic() - started
        click(panel, "刷新")
        panel.get_by_text("已覆盖", exact=True).wait_for()
        slot = panel.get_by_role("spinbutton", name="共享水位")
        slot.fill("1")
        slot.press("Tab")
        lowered = save()
        require(lowered["coverage"]["stock"]["readyEntries"] > 1, "Lowering purged inventory")
        require(lowered["policy"]["sharedCount"] == 1 and lowered["policy"]["revision"] == 2,
                "Unexpected saved revision")
        # A parked service has no Refill Producer. Only a new NORMAL demand should adopt the edit.
        sim.control("behavior", account="max", firstMs=1000, intervalMs=5, chunks=2)
        require(task == turn("reasoning", "remote-b"), "Replaced service Task")
        run.wait_for(lambda: http(POLICY).get("observedRevision") == 2, 8, "adoption")
        run.restart()
        require(http(POLICY)["policy"] == lowered["policy"], "Policy lost on restart")
        run.wait_for(ready, 75, "reconnected Hosts")
        require(task == turn("reasoning", "remote-b"), "Task identity changed on restart")
        print(f"PASS managed refill, two Hosts, 3 member receipts, shared 16 -> 1, first coverage {first:.3f}s")


if __name__ == "__main__":
    parser = ArgumentParser(description=__doc__)
    parser.add_argument("--runtime-zip", required=True, type=Path)
    parser.add_argument("--host-jar", required=True, type=Path)
    os.umask(0o077)
    with tempfile.TemporaryDirectory() as directory:
        verify(parser.parse_args(), Path(directory))
