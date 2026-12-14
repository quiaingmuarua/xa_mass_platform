"""Manual staging consumer. No provider credentials or production configuration writes."""
from concurrent.futures import ThreadPoolExecutor
from contextlib import contextmanager
import http.client
import json
import os
import secrets
import subprocess
import time

import anthropic
from coding_budget import Budget, admission
import coding_project as task
from coding_host import check, MODELS, SUPPLY
from public_baseline import digest, snapshot, release_pair, SSH


def management(key, path, body=None):
    conn = http.client.HTTPSConnection("staging.xamass.net", timeout=20)
    try:
        conn.request("GET" if body is None else "POST", "/api/v1/" + path,
                     None if body is None else json.dumps(body),
                     {"Authorization": "Bearer " + key, "Content-Type": "application/json"})
        response = conn.getresponse()
        check(response.status in (200, 204), "Unexpected management response")
        data = response.read()
        return json.loads(data) if data else None
    finally:
        conn.close()


def receipt(target, record):
    # The only stdout from the remote process is a boolean. No journal text leaves the machine.
    script = """import subprocess
needle = """ + repr(record + " bytes=") + """
data = subprocess.check_output(["journalctl", "-u", "xa-mass.service", "--since", "10 minutes ago",
                                "--no-pager", "--grep", "Messages verified messageId=", "-o", "cat"])
print(int(any(needle in line for line in data.decode(errors="replace").splitlines())))
"""
    return subprocess.run([*SSH, "--", target, "python3", "-B", "-"], input=script.encode(),
                          capture_output=True, timeout=20, check=True).stdout.strip() == b"1"


@contextmanager
def pause(key, eligible, first):
    check(len(eligible) == 2 and digest(first) in eligible, "Unexpected DeepSeek replica")
    group = "worker-groups/chat-workers/workers"
    rows = management(key, "runtime-view/" + group + ":preview", 100)["workers"]
    peer, = [r["workerId"] for r in rows if r["workerId"] != first and digest(r["workerId"]) in eligible]
    path = group + "/" + first
    try:
        management(key, path + ":pause-scheduling", {})
        until = time.monotonic() + 35
        while True:
            states = management(key, "runtime-view/" + group + ":scheduling-observe", [peer])["statesByWorkerId"]
            if states.get(peer) == "hot-score-overdue":
                break
            check(time.monotonic() < until, "Peer not eligible")
            time.sleep(.3)
        yield
    finally:
        management(key, path + ":resume-scheduling", {})


def flash(base, key, work, failure, marker, pause_first, proof):
    """A synthetic development conversation plus two independent parallel reviews."""
    tools = [
        dict(name=name, description=desc, input_schema=dict(type="object", properties=props,
                                                            required=list(props), additionalProperties=False))
        for name, desc, props in [
            ("read_source", "Read pagination.py and its tests", {}),
            ("read_test_failure", "Read the failing case and its random report ID", {"test_id": {"type": "string"}}),
            ("submit_fix", "Submit an entire replacement Python function and the test report ID",
             {"source": {"type": "string"}, "report_id": {"type": "string"}})]]
    messages = [dict(role="user", content="Read pagination.py, inspect test_exact, then repair page_count. "
                     "Submit a single Python function with exactly the original signature and a single return "
                     "using integer arithmetic only. No imports, docstrings or Markdown. Include the report ID.")]
    with anthropic.Anthropic(base_url=base, auth_token=key, max_retries=0, timeout=100) as sdk:
        def invoke(history, tool=None):
            choice = dict(type="tool", name=tool) if tool else dict(type="none")
            with sdk.messages.stream(model=MODELS["deepseek-tools"], messages=history, tools=tools,
                                     tool_choice=choice, thinking={"type": "disabled"}, max_tokens=2048) as stream:
                worker = stream.response.headers["X-XA-Worker-Id"]
                parts = [e.delta.partial_json for e in stream if e.type == "content_block_delta"
                         and e.delta.type == "input_json_delta"]
                msg = stream.get_final_message()
            if not tool:
                check(msg.stop_reason == "end_turn", "Unexpected text terminal")
                return worker, "".join(b.text for b in msg.content if b.type == "text")
            calls = [b for b in msg.content if b.type == "tool_use"]
            check(msg.stop_reason == "tool_use" and len(calls) == 1 and calls[0].name == tool and calls[0].id,
                  "Unexpected tool call")
            call = calls[0]
            check(json.loads("".join(parts) or "{}") == call.input, "Incorrect tool fragments")
            history.append(dict(role="assistant", content=msg.content))
            return worker, call

        def result(call, value):
            messages.append(dict(role="user", content=[dict(type="tool_result", tool_use_id=call.id,
                                                            content=json.dumps(value))]))

        first, source = invoke(messages, "read_source")
        result(source, dict(source=task.source(work), tests=task.TESTS))
        with pause_first(first):
            second, report = invoke(messages, "read_test_failure")
        check(first != second and report.input == {"test_id": "test_exact"}, "Unverified cross-Worker follow-up")
        proof["crossWorker"] = True
        result(report, dict(failure, report_id=marker))
        proof["attempts"] = []
        for attempt in range(2):
            _, fix = invoke(messages, "submit_fix")
            check(fix.input.get("report_id") == marker, "Missing tool context")
            text = fix.input["source"]
            check(isinstance(text, str) and len(text.encode()) < 4096, "Unexpected source size")
            (work / "pagination.py").write_text(text)
            verdict, _ = task.test_project(work)
            proof["attempts"].append(verdict)
            result(fix, dict(public=verdict["public"], hidden=verdict["hidden"],
                             instruction="If either failed correct the function, otherwise wait for review."))
            if verdict["public"] and verdict["hidden"]:
                proof["repaired"] = True
                break
        check(proof.get("repaired"), "Independent tests failed")

        def review(topic):
            return invoke([dict(role="user", content="Review this function for " + topic +
                           ". Give a short explanation and two concrete unit tests.\n" + text)])[0]
        with ThreadPoolExecutor(2) as pool:
            workers = list(pool.map(review, ("empty inputs", "exact multiples")))
        proof["distinctParallelWorkers"] = len(set(workers)) == 2
        time.sleep(66)
        messages.append(dict(role="user", content="Return the exact report_id from read_test_failure and "
                              "explain in one sentence why the fix works."))
        _, final = invoke(messages)
        proof["idleFollowup"] = marker in final
        check(proof["idleFollowup"] and proof["distinctParallelWorkers"], "Incomplete idle or parallel evidence")


def run(args, work, evidence, project, executions, budget_info):
    key = os.environ.pop("XA_MASS_API_KEY")
    args.pair = release_pair(args)
    model = MODELS[args.case]
    check(management(key, "me")["userId"] == "1000", "Unexpected staging caller")
    catalog = management(key, "llm/catalog")
    check(model in catalog["models"] and (model in catalog["playgroundModels"]) == (args.case == "deepseek-tools"),
          "Model access mismatch")
    fleet = snapshot(args)
    provider, = [p for p in SUPPLY if SUPPLY[p][0] == args.case]
    workers = {w: dict(host=h, provider=p, ordinal=n)
               for w, (h, p, n) in fleet["lab"]["sources"].items() if p == provider}
    check(len(workers) == SUPPLY[provider][1], "Missing verified direct resources")
    evidence.update(stage=args.case, release=args.pair, workers=workers, sdk=anthropic.__version__)
    directory = work / "coding-task"
    task.project(directory)
    before, failure = task.test_project(directory)
    check(not before["public"] and not before["hidden"], "Expected a real failing fixture")
    project["before"] = before
    token, marker = secrets.token_urlsafe(32), secrets.token_hex(12)
    bridge = work / "bridge" if args.case == "claude-code" else None
    budget = Budget(args.budget, args.case, public=True)
    try:
        with admission(None, token, budget, workers, lambda r: receipt(args.runtime_ssh, r),
                       bridge, public_key=key) as base:
            if bridge:
                task.claude(args.claude, directory, bridge, token, marker, budget, project)
            else:
                flash(base, token, directory, failure, marker, lambda first: pause(key, workers, first), project)
    finally:
        budget_info.update(budget.summary())
        for row in budget.rows:
            message = row.pop("messageId")
            row["messageIdSha256"] = digest(message) if message else None
            executions.append(row)
    check(not budget.rejected and executions and all(t["terminal"] == "complete" and t["receiptVerified"]
          and t["messageStop"] for t in executions), "Public execution not verified")
    check(len({t["messageIdSha256"] for t in executions}) == len(executions), "Duplicate message")
    check(snapshot(args)["runtime"] == fleet["runtime"], "Runtime or resource identity changed")
    evidence.update(stage="complete", passed=True)
