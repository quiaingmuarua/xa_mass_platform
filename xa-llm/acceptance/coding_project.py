"""Synthetic project, independent test oracle and isolated official clients."""
import ast
from contextlib import contextmanager
from hashlib import sha256
import json
import hashlib
from pathlib import Path
import re
import platform
import socket
import socketserver
import shutil
import threading
import sys
import secrets
import subprocess
import time
import uuid

from coding_host import MODELS, check

IMAGE = "python@sha256:9ef1a599f863231c3d91e941389bfdc4a2d6070557243d54df1a4e57015b960e"
CLAUDE_SHA = "8c07fd11c7a81970e15fd44fc94ebd1cb5afe83ffd013ef35fceab64185a15d2"
SOURCE = """def page_count(total: int, page_size: int) -> int:
    return total // page_size + 1
"""
TESTS = """import unittest
from pagination import page_count


class PaginationTest(unittest.TestCase):
    def test_empty(self):
        self.assertEqual(page_count(0, 10), 0)

    def test_exact(self):
        self.assertEqual(page_count(20, 10), 2)

    def test_partial(self):
        self.assertEqual(page_count(21, 10), 3)
"""
README = """Fix page_count for non-negative integer totals and positive integer page sizes.
Return the smallest integer count needed. Empty collections have zero pages.
Keep the signature. Use only integer arithmetic. Change only pagination.py.
"""
# Only this small function is evaluated. Hidden assertions run in the parent.
FLAGS = ["--network=none", "--read-only", "--cap-drop=ALL", "--security-opt=no-new-privileges",
         "--pids-limit=96", "--memory=768m", "--user=65534:65534", "--tmpfs=/tmp:rw,nosuid,size=64m",
         "--pull=never", "-w", "/task"]


def docker(*args, timeout=25, stdin=None):
    proc = subprocess.run(["docker", *args], input=stdin, capture_output=True, timeout=timeout)
    check(proc.returncode == 0, "Isolated container command failed")
    return proc.stdout


@contextmanager
def container(*args):
    name = "llm-coding-" + uuid.uuid4().hex
    try:
        docker("run", "-d", "--name", name, *FLAGS, *args)
        yield name
    finally:
        docker("rm", "-f", name)


def project(path):
    path.mkdir()
    for name, body in (("README.md", README), ("pagination.py", SOURCE), ("test_pagination.py", TESTS)):
        (path / name).write_text(body)
        (path / name).chmod(0o644)
    # The container sees only the scratch project. The parent temporary directory is private.
    path.chmod(0o777)
    (path / "pagination.py").chmod(0o666)


def source(path):
    check({p.name for p in path.iterdir()} == {"README.md", "pagination.py", "test_pagination.py"},
          "Unexpected workspace changes")
    for p in path.iterdir():
        check(not p.is_symlink() and p.is_file() and p.stat().st_nlink == 1 and p.stat().st_size < 4096,
              "Unexpected file type")
    check((path / "test_pagination.py").read_text() == TESTS and (path / "README.md").read_text() == README,
          "Fixture tampered")
    return (path / "pagination.py").read_text()


def test_project(path, *, report_failure=False):
    text = source(path)
    try:
        tree = ast.parse(text)
    except SyntaxError:
        return dict(public=False, hidden=False, syntaxError=True, hash=sha256(text.encode()).hexdigest()), {}
    check(len(tree.body) == 1 and isinstance(tree.body[0], ast.FunctionDef) and
          tree.body[0].name == "page_count" and ast.dump(tree.body[0].args) == ast.dump(ast.parse(SOURCE).body[0].args)
          and not tree.body[0].decorator_list, "Invalid function")
    for node in ast.walk(tree):
        check(isinstance(node, (ast.Module, ast.FunctionDef, ast.arguments, ast.arg, ast.Name, ast.Load, ast.Return,
                                ast.BinOp, ast.Add, ast.Sub, ast.Mult, ast.FloorDiv, ast.Mod, ast.UnaryOp,
                                ast.USub, ast.Constant, ast.If, ast.IfExp, ast.Compare, ast.Eq, ast.NotEq,
                                ast.LtE, ast.Gt, ast.Lt, ast.GtE, ast.Expr)), "Use only integer arithmetic")
    size = 7 + secrets.randbelow(88)
    count = 3 + secrets.randbelow(93)
    cases = [(size * count, size), (0, 1), (1, 1), (size - 1, size), (size + 1, size), (10**16 + 1, 3)]
    if report_failure:
        cases.append((20, 10))
    script = """import json, unittest, sys
import test_pagination as tests
suite = unittest.defaultTestLoader.loadTestsFromModule(tests)
status = unittest.TextTestRunner(stream=sys.stderr).run(suite)
print(json.dumps([status.wasSuccessful(), [tests.page_count(n, s) for n,s in json.loads(sys.argv[1])]]))
"""
    with container("-v", f"{path}:/task:ro", IMAGE, "sleep", "30") as name:
        raw = docker("exec", name, "python", "-B", "-c", script, json.dumps(cases), timeout=10)
    public, actual = json.loads(raw)
    expected = [(n + s - 1) // s for n, s in cases]
    result = dict(public=public, hidden=actual == expected, hash=sha256(text.encode()).hexdigest())
    if report_failure:
        result["exact"] = dict(total=20, page_size=10, expected=2, actual=actual[-1])
    return result, dict(total=cases[0][0], page_size=size, expected=count, actual=actual[0])


def deepseek(base, consumer, failure, marker, pause, proof):
    import anthropic
    tools = [dict(name="read_test_failure", description="Read the failed test result",
                  input_schema={"type": "object", "properties": {"test_id": {"type": "string"}},
                                "required": ["test_id"], "additionalProperties": False})]
    messages = [dict(role="user", content="Debug pagination.py. Call read_test_failure with test_id=test_exact. "
                     "Then report the exact report_id, expected and actual page counts, and explain the error.")]
    with anthropic.Anthropic(base_url=base, auth_token=consumer, max_retries=0, timeout=75) as client:
        def request(choice):
            with client.messages.stream(model=MODELS["deepseek-tools"], messages=messages, max_tokens=512,
                                        tools=tools, tool_choice=choice, thinking={"type": "disabled"}) as stream:
                worker = stream.response.headers["X-XA-Worker-Id"]
                fragments = [e.delta.partial_json for e in stream if e.type == "content_block_delta"
                             and e.delta.type == "input_json_delta"]
                return worker, stream.get_final_message(), fragments

        first, reply, chunks = request(dict(type="tool", name="read_test_failure"))
        calls = [b for b in reply.content if b.type == "tool_use"]
        check(reply.stop_reason == "tool_use" and len(calls) == 1 and chunks, "Missing tool delta")
        call, = calls
        check(call.name == tools[0]["name"] and call.id and
              json.loads("".join(chunks)) == call.input == {"test_id": "test_exact"}, "Invalid tool call")
        report = json.dumps(dict(failure, report_id=marker))
        messages.extend([dict(role="assistant", content=reply.content), dict(role="user", content=[
            dict(type="tool_result", tool_use_id=call.id, content=report)])])
        proof.update(inputFragments=len(chunks), toolResult=True)
        with pause(first):
            second, answer, _ = request(dict(type="none"))
        text = " ".join(b.text for b in answer.content if b.type == "text")
        numbers = re.findall(r"\d+", text.replace(marker, ""))
        check(first != second and answer.stop_reason == "end_turn" and marker in text and
              all(str(failure[k]) in numbers for k in ("expected", "actual")), "Unverified tool follow-up")
        proof.update(crossWorker=True, recoveredFailure=True)


# TCP is confined to the container's loopback. The sole route out is the run's admission socket.
RELAY = """import os,socket,socketserver,shutil,threading
class Bridge(socketserver.BaseRequestHandler):
 def handle(self):
  with socket.socket(socket.AF_UNIX) as peer:
   peer.connect('/guard')
   def upload():
    try:shutil.copyfileobj(self.request.makefile('rb',buffering=0), peer.makefile('wb',buffering=0))
    except OSError:pass
   threading.Thread(target=upload,daemon=True).start()
   shutil.copyfileobj(peer.makefile('rb',buffering=0),self.request.makefile('wb',buffering=0))
port = int(os.getenv('GATEWAY_PORT', '8127'))
with socketserver.ThreadingTCPServer(('127.0.0.1', port),Bridge) as srv:srv.serve_forever()
"""


@contextmanager
def codex_session(cli, work, gate):
    """On Linux use the existing offline coding container. The relay carries opaque TLS only."""
    if sys.platform != "linux":
        yield dict(codex=str(cli.absolute()))
        return

    arch = {"x86_64": "x64", "aarch64": "arm64"}[platform.machine()]
    package = cli.absolute().parent.parent / "@openai" / ("codex-linux-" + arch)
    binary, = (package / "vendor").glob("*/bin/codex")
    version = json.loads((package / "package.json").read_text())["version"]
    check(version == "0.180.0-linux-" + arch, "Unexpected Codex native package")
    port = gate.config.https_port

    class Route(socketserver.BaseRequestHandler):
        def handle(self):
            with socket.create_connection(("127.0.0.1", port), timeout=90) as upstream:
                def copy(source, target):
                    try:
                        with source.makefile("rb", buffering=0) as reader, target.makefile("wb", buffering=0) as writer:
                            shutil.copyfileobj(reader, writer)
                        target.shutdown(socket.SHUT_WR)
                    except OSError:
                        pass
                threading.Thread(target=copy, args=(self.request, upstream), daemon=True).start()
                copy(upstream, self.request)

    path = work / "codex-project"
    bridge = work / "guard"
    with socketserver.ThreadingUnixStreamServer(str(bridge), Route) as server:
        server.daemon_threads = True
        bridge.chmod(0o666)  # Its parent is private. Mount only the socket and the public test CA.
        threading.Thread(target=server.serve_forever, daemon=True).start()
        try:
            with container("-v", f"{binary}:/codex:ro", "-v", f"{bridge}:/guard",
                           "-v", f"{path}:/task", "-v", f"{path}/README.md:/task/README.md:ro",
                           "-v", f"{path}/test_pagination.py:/task/test_pagination.py:ro",
                           "-v", f"{gate.ca_file}:/ca.pem:ro", "-v", f"{work}/models.json:/models.json:ro",
                           "--tmpfs=/state:rw,uid=65534,gid=65534,mode=0700,size=64m",
                           "-e", "HOME=/state", "-e", "CODEX_CA_CERTIFICATE=/ca.pem",
                           "-e", "SSL_CERT_FILE=/ca.pem", "-e", f"GATEWAY_PORT={port}",
                           IMAGE, "python", "-B", "-c", RELAY) as name:
                yield dict(codexContainer=name)
        finally:
            server.shutdown()


@contextmanager
def coding_session(binary, path, bridge, consumer, budget, proof, *, target, search=False):
    model = MODELS["claude-code"]
    with binary.open("rb") as src:
        check(hashlib.file_digest(src, "sha256").hexdigest() == CLAUDE_SHA, "Unexpected Claude Code binary")
    mounts = [] if search else ["-v", f"{path}/README.md:/task/README.md:ro",
                                "-v", f"{path}/test_pagination.py:/task/test_pagination.py:ro"]
    with container("-v", f"{binary}:/cli:ro", "-v", f"{bridge}:/guard", "-v", f"{path}:/task",
                   *mounts,
                   "-e", "HOME=/tmp/home", "-e", "CLAUDE_CONFIG_DIR=/tmp/config",
                   "-e", "ANTHROPIC_BASE_URL=http://127.0.0.1:8127/api/v1/llm",
                   "-e", "CLAUDE_CODE_DISABLE_NONESSENTIAL_TRAFFIC=1", "-e", "DISABLE_AUTOUPDATER=1",
                   *[f"-eANTHROPIC_{field}={model}" for field in
                     ("MODEL", "DEFAULT_HAIKU_MODEL", "DEFAULT_SONNET_MODEL", "DEFAULT_OPUS_MODEL")],
                   IMAGE, "python", "-B", "-c", RELAY) as name:
        version = docker("exec", name, "/cli", "--version").decode().split()[0]
        check(version == "2.1.346", "Unexpected Claude Code version")
        proof.update(clientVersion=version, attempts=[])
        session = str(uuid.uuid4())
        tools = ["Read", "Grep", "Glob"] if search else ["Read"]

        def ask(prompt):
            start = len(budget.rows)
            check(start < budget.limit and not budget.failed, "No budget left for correction")
            record = dict(read=0, edit=0, successfulTools=0)
            proof["attempts"].append(record)
            begin = time.monotonic()
            proc = subprocess.run(["docker", "exec", "-i", name, "sh", "-c",
                'read -r ANTHROPIC_AUTH_TOKEN; export ANTHROPIC_AUTH_TOKEN; exec /cli "$@"', "run",
                "--bare", "-p", prompt, "--resume" if len(proof["attempts"]) > 1 else "--session-id", session,
                "--model", model, "--tools", ",".join(tools + ["Edit"]), "--allowedTools", *tools, f"Edit(./{target})",
                "--permission-mode", "dontAsk", "--strict-mcp-config", "--output-format", "stream-json",
                "--verbose", "--max-turns", str(budget.limit - start)], input=(consumer + "\n").encode(),
                capture_output=True, timeout=300)
            record.update(exit=proc.returncode, elapsedMs=round(1000 * (time.monotonic() - begin)),
                          requests=len(budget.rows)-start)
            calls, returned = {}, set()
            done = False
            for line in proc.stdout.splitlines():
                if not line.startswith(b"{"):
                    continue
                item = json.loads(line)
                if item.get("type") == "result":
                    done = not item.get("is_error")
                blocks = (item.get("message") or {}).get("content", [])
                if not isinstance(blocks, list):
                    continue
                for block in blocks:
                    if block["type"] == "tool_use":
                        calls[block["id"]] = (block["name"], Path(block["input"].get("file_path", "")).name)
                    elif block["type"] == "tool_result" and not block.get("is_error"):
                        returned.add(block["tool_use_id"])
            successful = [calls[i] for i in returned if i in calls]
            record.update(read=sum(t == "Read" for t, _ in successful),
                          edit=successful.count(("Edit", Path(target).name)), successfulTools=len(successful))
            check(proc.returncode == 0 and done and len(budget.rows) > start and not budget.failed,
                  "Unconfirmed CLI run")
            return successful

        yield ask


def claude(binary, path, bridge, consumer, marker, budget, proof):
    with coding_session(binary, path, bridge, consumer, budget, proof, target="pagination.py") as ask:
        prompt = ("Task " + marker + ". Read pagination.py and test_pagination.py using Read, then fix only "
                  "pagination.py using Edit. For total>=0 and page_size>0 compute the page count correctly "
                  "using only integer arithmetic, including empty lists. Preserve signature. Tests run separately. "
                  "Do not use other tools. After editing, stop and briefly describe the change.")
        for attempt in range(2):
            successful = ask(prompt)
            record = proof["attempts"][-1]
            if not attempt:
                check(all(("Read", f) in successful for f in ("pagination.py", "test_pagination.py")),
                      "Missing successful source/test reads")
            check(record["edit"] and source(path) != SOURCE, "Missing successful edit")
            result, _ = test_project(path)
            record["tests"] = result
            if result["public"] and result["hidden"]:
                proof["repaired"] = True
                break
            prompt = ("The independent test run failed. Public tests passed: " + str(result["public"]) +
                      ". Hidden boundary checks passed: " + str(result["hidden"]) +
                      ". Correct pagination.py once using Edit. Keep the signature and use only integer arithmetic.")
        check(proof.get("repaired"), "Tests still failing")


if __name__ == "__main__":
    # Only the fixed task and a public counterexample cross the process boundary.
    from sys import argv
    verdict, _ = test_project(Path(argv[1]), report_failure=True)
    print(json.dumps(verdict))
