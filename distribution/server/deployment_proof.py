"""Linux package proof. Run under unshare -n. No common services or application data."""

from contextlib import ExitStack, contextmanager
import hashlib
import io
import signal
from http.client import HTTPSConnection
import json
import os
from pathlib import Path
import shutil
import socket
import ssl
import subprocess
import sys
import tempfile
import time
import zipfile

from test_postgres import TestPostgres


def run(*args, **opts):
    return subprocess.run(args, check=True, capture_output=True, text=True, timeout=160, **opts).stdout.strip()


def write(path, content):
    path.write_text(content)
    path.chmod(0o600)
    return str(path)


def unpack(archive, root):
    run("unzip", "-q", archive, "-d", root)
    (package,) = root.glob("xa-mass-server-runtime-*")
    entry = package / "xa-mass"
    assert entry.stat().st_mode & 0o111, "Extracted launcher has no executable mode"
    assert os.access(entry, os.X_OK), "The proof installation filesystem must permit direct execution"
    return package


@contextmanager
def namespace_units(name, folder):
    owned = []
    try:
        for unit in (name + ".service", name + "-ingress.service"):
            path = Path("/etc/systemd/system") / unit
            drop = Path("/run/systemd/system") / (unit + ".d")
            assert not (path.exists() or drop.exists())
            drop.mkdir()
            owned.append((unit, path, drop))
            (drop / "network.conf").write_text(f"[Service]\nNetworkNamespacePath=/proc/{os.getpid()}/ns/net\n")
        yield
    finally:
        for unit, path, drop in reversed(owned):
            subprocess.run(["systemctl", "stop", unit], capture_output=True, timeout=150)
            subprocess.run(["systemctl", "disable", unit], capture_output=True, timeout=30)
            if path.exists() and str(folder) in path.read_text():
                path.unlink()
            (drop / "network.conf").unlink(missing_ok=True)
            drop.rmdir()
        run("systemctl", "daemon-reload")


def certificate(d):
    run(
        "openssl",
        "req",
        "-x509",
        "-newkey",
        "rsa:2048",
        "-nodes",
        "-days",
        "2",
        "-subj",
        "/CN=console.example.com",
        "-addext",
        "subjectAltName=DNS:console.example.com,DNS:workers.example.com",
        "-keyout",
        d / "key.pem",
        "-out",
        d / "cert.pem",
    )
    (d / "key.pem").chmod(0o600)


def takeover(stack, release, pg, scope, redis_url, gate, admin, master, host, manifest, confirmation):
    """Use a stopped v4.29.0 source, the existing proof gateway and its private namespace."""
    assert os.getuid() == 0 and not os.path.samefile("/proc/self/ns/net", "/proc/1/ns/net")
    d = Path(stack.enter_context(tempfile.TemporaryDirectory(dir="/opt", prefix="xa-takeover-")))
    d.chmod(0o755)
    stack.enter_context(namespace_units(d.name, d))
    gate.stop()
    version = json.loads((release / "manifest.json").read_bytes())["version"]
    (release / "xa-mass").chmod(0o755)
    for name in ("server.key", "server.pem"):
        shutil.copyfile(gate.directory / name, d / name)
        (d / name).chmod(0o600)
    import yaml

    # Reuse the exact pool dimensions and lease of the stopped service Task.
    topology = yaml.safe_load((release / "examples/consumer-business/runtime.yaml").read_text())
    original = yaml.safe_load((manifest.parent / "inputs/llm.yaml").read_text())["xa"]["mass"]
    topology["xa"]["mass"]["worker-assembly"] = original["worker-assembly"]
    topology["xa"]["mass"]["kernel-pacer"] = {"execution-lease-by-group": {"chat-workers": "60s"}}
    cfg = dict(
        deployment=dict(id=pg.name),
        runtime={
            "service": d.name,
            "user": "nobody",
            "install-root": str(d / "installed"),
            "configuration-root": str(d / "etc"),
            "http-port": gate.config.runtime_port,
            "adapter-port": gate.config.adapter_port,
            "host-config": write(d / "topology.yaml", json.dumps(topology)),
            "groups-file": str(release / "examples/consumer-business/worker-groups.json"),
        },
        database={
            "url": pg.environment(scope)["XA_MASS_DATABASE_URL"],
            **{
                role: {"username": "xa_mass_" + role, "password-file": str(pg.root / (role + ".password"))}
                for role in ("runtime", "migrator")
            },
        },
        redis={"scope": scope, "url-file": write(d / "redis-url", redis_url)},
        ingress={
            "enabled": True,
            "console-host": "localhost",
            "worker-host": "127.0.0.1",
            "certificate-file": str(d / "server.pem"),
            "private-key-file": str(d / "server.key"),
            "trust-file": str(gate.ca_file),
            "http-port": gate.config.http_port,
            "https-port": gate.config.https_port,
        },
        applications={
            "messages": {"enabled": True},
            "batch-checks": {"enabled": True},
            "llm": {
                "enabled": True,
                "remote-supply": True,
                "remote-management": True,
                "managed-supply": True,
                "host-key": host,
                "candidate-count": 16,
                "master-key-file": str(master),
            },
        },
        initialization={"import-manifest": str(manifest), "confirmation": confirmation},
        acceptance={
            "administrator-key-file": write(d / "admin", admin),
            "evidence-directory": str(d / "evidence"),
        },
    )
    conf = write(d / "deployment.yaml", json.dumps(cfg))
    result = subprocess.run(
        [release / "xa-mass", "deploy", "--version", "v" + version, "--config", conf],
        capture_output=True,
        cwd=d,
        timeout=200,
    )
    data = json.loads(result.stdout)
    assert (
        result.returncode == 2
        and data["stage"] == "Verify"
        and data["nextAction"].startswith("Check managed credentials")
    ), (data["code"], data["stage"], data.get("nextAction"))
    process_root = Path(f"/proc/{data['runtimePid']}/root")
    args = (process_root.parent / "cmdline").read_bytes().split(b"\0")
    (key_arg,) = [a for a in args if a.startswith(b"--xa.mass.scenarios.llm.encryption.key-file=")]
    private_key = process_root / key_arg.split(b"=", 1)[1].decode().lstrip("/")
    assert private_key.stat().st_mode & 0o777 == 0o400
    assert private_key.read_bytes() == Path(master).read_bytes()
    assert (process_root / "run" / (d.name + "-llm-key")).stat().st_mode & 0o777 == 0o700
    print(
        "PASS installed imported PG with Messages and Batch Checks, ordinary traffic remains restricted",
        flush=True,
    )

    class ManagedProcess:
        def poll(self):
            return (
                None
                if run("systemctl", "show", d.name, "-p", "MainPID", "--value") == str(data["runtimePid"])
                else 1
            )

    return ManagedProcess()


def compatible_fixture(package, work):
    """Explicitly synthetic: package one additive migration with the same Runtime contract."""
    target = work / "future"
    shutil.copytree(package, target)
    manifest = json.loads((target / "manifest.json").read_bytes())
    manifest["version"] = "995.1.1"
    (target / "manifest.json").write_text(json.dumps(manifest))
    jar = target / manifest["serverJar"]
    with zipfile.ZipFile(jar) as source, zipfile.ZipFile(jar.with_suffix(".tmp"), "w") as output:
        for entry in source.infolist():
            data = source.read(entry)
            if entry.filename.startswith("BOOT-INF/lib/xa-mass-server-jvm-"):
                buf = io.BytesIO(data)
                with zipfile.ZipFile(buf, "a") as nested:
                    nested.writestr(
                        "db/migration/V995__deployment_test.sql",
                        "ALTER TABLE platform.users ADD COLUMN review_note text;\n",
                    )
                data = buf.getvalue()
            output.writestr(entry, data)
    jar.with_suffix(".tmp").replace(jar)
    index = target / "payload.sha256"
    index.write_text(
        "".join(
            hashlib.sha256(file.read_bytes()).hexdigest() + "  " + file.relative_to(target).as_posix() + "\n"
            for file in sorted(target.rglob("*"))
            if file.is_file() and file != index
        )
    )
    return target / "xa-mass"


def million(pg):
    pg.sql(
        """INSERT INTO llm.usage_calls (
        call_id,user_id,started,finished,duration,first_text,requested_model,model,streaming,input_bytes,
        message_id,task_id,submitted,worker,host,instance,upstream_status,upstream_model,gateway_status,
        native_stop,verified,terminal,write_failed,outcome,key_id,maker,channel,applied_revision,entrypoint,
        input,output,cache_read,cache_write,price_revision,input_price,output_price,read_price,write_price,
        pricing,amount,input_value,output_value,read_value,write_value)
        SELECT gen_random_uuid(), 'member-'||(n%100), 1700000000000+n*7700::bigint,1700000001000+n*7700::bigint,
               1000000000,500000000,'lab','lab',true,128,gen_random_uuid(),gen_random_uuid(),true,
               'worker-'||(n%1000),'host','instance',200,'lab',200,true,true,true,false,'completed',
               'test-key-'||(n%100),'lab','direct',1,'native',10000,2000,90000,0,1,'1','5','0.1','1.25',
               'priced',29000000000,10000000000,10000000000,9000000000,0 FROM generate_series(1,1000000) n"""
    )
    print(
        "million rows, PG table plus indexes",
        pg.sql("select pg_total_relation_size('llm.usage_calls')").strip(),
    )


def restore(pg, package, point):
    backup = Path(point) / "postgresql"
    original = pg.name
    pg.new_database()
    try:
        env = pg.environment(original, "migrator")
        env["XA_MASS_DATABASE_DEPLOYMENT_ID"] = original
        t = time.monotonic()
        run(
            sys.executable,
            "-IB",
            package / "tools/xa_mass_db.py",
            "restore",
            backup,
            env={**os.environ, **env, "PATH": str(pg.bin) + ":" + os.environ["PATH"]},
        )
        elapsed = round(time.monotonic() - t, 3)
        assert pg.sql("SELECT count(*),sum(amount) FROM llm.usage_calls").strip() == "1000000|29000000000000000"
        print(
            "PASS million-row recovery",
            (backup / "xa-mass.dump").stat().st_size,
            "bytes, restore seconds",
            elapsed,
        )
    finally:
        pg.name = original


def exercise(archive, *, repeats=10, host=None, scale=False, forward=None):
    assert os.getuid() == 0 and not os.path.samefile("/proc/self/ns/net", "/proc/1/ns/net")
    run("ip", "link", "set", "lo", "up")
    with ExitStack() as stack:
        d = Path(stack.enter_context(tempfile.TemporaryDirectory(dir="/opt", prefix="xa-proof-")))
        d.chmod(0o755)
        name = d.name
        pg = stack.enter_context(TestPostgres())
        package = unpack(archive.resolve(), d)
        info = json.loads((package / "manifest.json").read_bytes())
        command = package / "xa-mass"
        stack.enter_context(namespace_units(name, d))
        redis = subprocess.Popen(
            ["redis-server", "--bind", "127.0.0.1", "--save", "", "--appendonly", "no"],
            cwd=d,
            stdout=subprocess.DEVNULL,
        )
        stack.callback(redis.wait, 10)
        stack.callback(redis.terminate)
        # The consumer has the ZIP only. No checkout paths, PYTHONPATH or Gradle cache in its environment.
        env = {"PATH": "/usr/sbin:/usr/bin:/sbin:/bin", "HOME": str(d), "LC_ALL": "C.UTF-8"}
        seed = d / "seed"
        run(command, "admin-seed", "--output", seed, cwd=d, env=env)
        admin = (seed / "administrator.key").read_text()
        conf = d / "deployment.yaml"
        certificate(d)
        r = pg.environment(pg.name)
        config = dict(
            deployment=dict(id=pg.name),
            runtime={
                "service": name,
                "user": "nobody",
                "install-root": str(d / "installed"),
                "configuration-root": str(d / "etc"),
                "http-port": 18182,
                "adapter-port": 18183,
            },
            database={
                "url": r["XA_MASS_DATABASE_URL"],
                **{
                    role: {"username": "xa_mass_" + role, "password-file": str(pg.root / (role + ".password"))}
                    for role in ("runtime", "migrator")
                },
            },
            redis={"scope": pg.name, "url-file": write(d / "redis-url", "redis://127.0.0.1:6379/15")},
            ingress={
                "enabled": True,
                "console-host": "console.example.com",
                "worker-host": "workers.example.com",
                "certificate-file": str(d / "cert.pem"),
                "private-key-file": str(d / "key.pem"),
                "trust-file": str(d / "cert.pem"),
                "http-port": 18080,
                "https-port": 18443,
            },
            applications={},
            initialization={"administrator-seed": str(seed / "users.json")},
            acceptance={
                "administrator-key-file": str(seed / "administrator.key"),
                "evidence-directory": str(d / "evidence"),
            },
        )

        def cli(*extra, code=0, status=False):
            args = ["status"] if status else ["deploy", "--version", "v" + info["version"]]
            t = time.monotonic()
            p = subprocess.run(
                [command, *args, "--config", conf, *extra],
                capture_output=True,
                text=True,
                cwd=d,
                env=env,
                timeout=230,
            )
            assert admin not in p.stdout + p.stderr
            if p.returncode != code:
                print("unexpected result", p.returncode, p.stdout[:700], p.stderr[:180], flush=True)
                for unit in (name, name + "-ingress", "xa-mass-deploy"):
                    tail = run("journalctl", "--no-pager", "-u", unit, "-n", "120", "-o", "cat")
                    for line in tail.splitlines():
                        if (
                            "Caused by:" in line
                            or "ERROR" in line
                            or "emerg" in line
                            or "Traceback" in line
                            or "Error:" in line
                        ) and admin not in line:
                            print(line[:166], flush=True)
                raise AssertionError("Deployment command failed")
            return json.loads(p.stdout), time.monotonic() - t

        def http(path, key=admin, data=None, source="127.0.0.1", expected=200, extra=None, stream=False, method=None):
            context = ssl.create_default_context(cafile=str(d / "cert.pem"))
            conn = HTTPSConnection("console.example.com", 18443, context=context, timeout=10)
            sock = socket.create_connection(("127.0.0.1", 18443), timeout=10, source_address=(source, 0))
            conn.sock = context.wrap_socket(sock, server_hostname="console.example.com")
            try:
                conn.request(
                    method or ("GET" if data is None else "POST"),
                    "/api/v1/" + path,
                    body=data if isinstance(data, bytes) else None if data is None else json.dumps(data),
                    headers={
                        "Authorization": "Bearer " + key,
                        "Content-Type": "application/json",
                        **(extra or {}),
                    },
                )
                reply = conn.getresponse()
                assert reply.status == expected, (path, reply.status)
                if path == "llm/v1/messages" and data is not None and expected == 200:
                    payload=reply.read()
                    assert b"message_stop" in payload if stream else json.loads(payload)["content"]
                    return reply.getheader("x-xa-message-id")
                if stream:
                    assert b"message_stop" in reply.read()
                    return reply.getheader("x-xa-message-id")
                return json.loads(reply.read()) if expected in (200, 201) else None
            finally:
                conn.close()

        def pid(unit=name):
            return run("systemctl", "show", unit, "-p", "MainPID", "--value")

        config["ingress"].update({"required-worker-connections": 1406, "required-per-credential": 1000})
        write(conf, json.dumps(config))
        assert cli("--dry-run", code=3)[0]["code"] == "INSUFFICIENT_INGRESS"
        config["ingress"]["limits"] = {
            "worker-processes": 2,
            "worker-connections": 8192,
            "worker-rlimit-nofile": 16384,
            "worker-connection-limit": 1280,
            "worker-total-connection-limit": 2048,
            "worker-requests-per-second": 200,
            "worker-request-burst": 640,
            "admin-requests-per-second": 500,
            "admin-request-burst": 1000,
            "http2-max-concurrent-streams": 256,
            "admin-keepalive-requests": 2000,
        }
        write(conf, json.dumps(config))
        if forward:
            from forward_upgrade import upgrade
            return upgrade(forward, stack, d, pg, package, host, admin, config, conf, cli, http, pid)
        # Exercise the resolved installer default through the actual Boot database entry.
        narrow = json.loads((seed / "users.json").read_bytes())
        member = next(role for role in narrow["roles"] if role["id"] == "member")
        member["permissions"] = ["platform.use"]
        trial = dict(config, initialization={"administrator-seed": write(d / "narrow.json", json.dumps(narrow))},
                     applications={"llm": {"enabled": True, "remote-supply": True}})
        write(conf, json.dumps(trial))
        assert cli("--dry-run", code=3)[0]["code"] == "INITIAL_ACCOUNT_PREFLIGHT"
        trial["applications"]["llm"]["member-creation-enabled"] = False
        write(conf, json.dumps(trial))
        assert cli("--dry-run")[0]["kind"] == "install" and not (d / "etc").exists()
        write(conf, json.dumps(config))
        assert cli("--dry-run")[0]["kind"] == "install" and not (d / "etc").exists()
        args = [command, "deploy", "--config", conf, "--version", "v" + info["version"]]
        with subprocess.Popen(args, env=env, cwd=d, stdout=subprocess.DEVNULL) as client:
            end = time.monotonic() + 60
            while (
                not (d / "etc/deployment-operation.json").exists()
                and time.monotonic() < end
                and client.poll() is None
            ):
                time.sleep(0.2)
            if client.poll() is None:
                client.terminate()
                client.wait(timeout=5)
                assert cli(code=3)[0]["code"] == "DEPLOYMENT_BUSY"
                end = time.monotonic() + 175
                while not (d / "etc/deployment.json").exists() and time.monotonic() < end:
                    if not int(pid("xa-mass-deploy")):
                        break
                    time.sleep(0.5)
                while int(pid("xa-mass-deploy")) and time.monotonic() < end:
                    time.sleep(0.25)
                assert (d / "etc/deployment.json").exists(), "Detached deployer did not finish"
                print("PASS client disconnect and concurrent deployment exclusion", flush=True)
        assert cli()[0]["status"] == "completed"
        assert http("me")["userId"] == "1000"
        http(
            "users",
            data=dict(
                userId="1321", displayName="Example", role="member", projectIds=[]
            ),
        )
        issued = http("users/1321/access-key", data={})["accessKey"]
        assert http("me", issued, source="127.0.0.2")["userId"] == "1321"
        before = pid()
        if scale:
            million(pg)
        print("PASS offline bootstrap, live TLS, platform login and issued access key", flush=True)
        write(conf, "# reordered input\n" + json.dumps(config, sort_keys=True, indent=2))
        web = pid(name + "-ingress")

        def nginx_children():
            return Path(f"/proc/{web}/task/{web}/children").read_text().split()

        children = nginx_children()
        user_count = pg.sql("select count(*) from platform.users")
        rank = pg.sql("select validated_rank from platform.deployment")
        durations = []
        for _ in range(repeats):
            result, duration = cli()
            assert result["code"] == "NO_CHANGE" and not result["changes"] and before == pid()
            assert pid(name + "-ingress") == web and children == nginx_children() and children
            assert pg.sql("select validated_rank from platform.deployment") == rank
            assert pg.sql("select count(*) from platform.users") == user_count
            durations.append(round(duration, 3))
        assert not (d / "installed/recovery").exists()
        print("PASS idempotent", durations, flush=True)
        assert max(durations) < 10
        assert cli(status=True)[0]["code"] == "NO_CHANGE"
        config["redis"]["scope"] = "test_wrong"
        write(conf, json.dumps(config))
        assert cli(code=3)[0]["code"] == "DEPLOYMENT_IDENTITY" and before == pid()
        config["redis"]["scope"] = pg.name
        write(conf, json.dumps(config))
        newer = compatible_fixture(package, d)
        # Kill only the synthetic operation, after schema commit and before publishing the new process.
        args = [newer, "deploy", "--config", conf, "--version", "v995.1.1"]
        op = d / "etc/deployment-operation.json"
        with subprocess.Popen(args, env=env, cwd=d, stdout=subprocess.PIPE) as client:
            deadline = time.monotonic() + 145
            backup_start = None
            while client.poll() is None and time.monotonic() < deadline:
                if op.exists():
                    record = json.loads(op.read_bytes())
                    if record["stage"] == "Backup" and backup_start is None:
                        backup_start = time.monotonic()
                    if record["stage"] == "Database" and backup_start:
                        print("backup seconds", round(time.monotonic() - backup_start, 3))
                        backup_start = None
                    if record["stage"] == "Install":
                        worker = int(pid("xa-mass-deploy"))
                        assert worker > 1 and os.fsencode(newer) in Path(
                            f"/proc/{worker}/cmdline"
                        ).read_bytes().split(b"\0")
                        os.kill(worker, signal.SIGKILL)
                        break
                time.sleep(0.025)
            assert client.wait(timeout=30) == 3
        assert pg.sql("SELECT count(*) FROM platform.flyway_schema_history WHERE version='995'").strip() == "1"
        http("me", issued, source="127.0.0.2", expected=503)
        point = record["recoveryPoint"]
        assert point and cli(code=3)[0]["code"] == "UNFINISHED_DEPLOYMENT"
        original = command
        command = newer
        version = info["version"]
        info["version"] = "995.1.1"
        update, _ = cli()
        assert (
            update["recoveryPoint"] == point
            and "backup" not in update["changes"]
            and "migrate" not in update["changes"]
        )
        assert http("me", issued)["userId"] == "1321" and before != pid()
        print("PASS compatible fixture, process cut at Install, reused backup and Migration")
        if scale:
            restore(pg, package, point)
        command = original
        info["version"] = version
        before = pid()
        minimum = int(pg.sql("select minimum_runtime_contract from platform.deployment"))
        # The additive fixture keeps the tested contract. Raise its floor above this binary for the refusal.
        pg.sql(f"update platform.deployment set minimum_runtime_contract={minimum + 1}")
        assert cli(code=3)[0]["code"] == "INCOMPATIBLE_RUNTIME" and before == pid()
        pg.sql(f"update platform.deployment set minimum_runtime_contract={minimum}")
        assert cli()[0]["status"] == "completed" and before != pid()
        assert http("me", issued)["userId"] == "1321"
        assert pg.sql("SELECT count(*) FROM platform.flyway_schema_history WHERE version='995'").strip() == "1"
        print("PASS blocked incompatible downgrade, compatible program rollback without PG rollback")
        before = pid()
        certificate(d)
        change, _ = cli()
        assert before == pid() and len(list((d / "installed/recovery").iterdir())) == 2
        assert change["status"] == "completed"
        print("PASS certificate replacement without Runtime restart", flush=True)
        config["runtime"]["http-port"] = 18189
        write(conf, json.dumps(config))
        with socket.socket() as busy:
            busy.bind(("127.0.0.1", 18189))
            busy.listen(1)
            assert cli(code=3)[0]["code"] == "PORT_IN_USE" and before == pid()
        assert cli()[0]["status"] == "completed" and before != pid()
        assert http("me", issued)["userId"] == "1321"
        print("PASS changed port, restart and preserved identity", flush=True)
        config["applications"]["llm"] = {"enabled": True, "remote-supply": True, "remote-management": True}
        config["acceptance"]["verify-after-restart"] = True
        write(conf, json.dumps(config))
        result, _ = cli(code=2)
        assert result["status"] == "pending_acceptance"
        state, _ = cli(status=True, code=2)
        assert state["operationId"] == result["operationId"] and state["nextAction"] == result["nextAction"]
        assert http("me")["userId"] == "1000"
        http("me", issued, source="127.0.0.2", expected=503)
        assert http("llm/usage/storage")["status"] == "ready"
        previous = pid()
        pending, _ = cli(code=2)
        assert pid() == previous and pending["operationId"] == result["operationId"]
        assert pending["recoveryPoint"] == result["recoveryPoint"]
        print("PASS pending LLM, restricted ingress and retry with same process and recovery point", flush=True)

        if host:
            sys.path.insert(0, str(Path(__file__).resolve().parents[2] / "xa-llm/acceptance"))
            from deployment_calls import approve_and_exercise

            messages = approve_and_exercise(d, host, stack, http, admin)
            proposal, _ = cli(code=2)
            assert proposal["code"] == "CONFIRM_CALLS" and proposal["operationId"] == result["operationId"], (
                proposal.get("code"), proposal.get("nextAction")
            )
            assert [v["messageDigest"] for v in proposal["actual"]["calls"]] == [
                hashlib.sha256(mid.encode()).hexdigest()[:12] for mid in messages
            ]
            assert not (d / "evidence/calls.json").exists()
            http("me", issued, source="127.0.0.2", expected=503)
            for attempt in range(2):
                args = ["--accept-calls", proposal["actual"]["confirmation"]] if attempt == 0 else []
                held, _ = cli(*args, code=2)
                assert held["code"] == "RESTART_VERIFICATION_REQUIRED" and pid() == previous
                http("me", issued, source="127.0.0.2", expected=503)
            run("systemctl", "restart", name)
            assert pid() != previous
            end = time.monotonic() + 120
            while True:
                try:
                    if len(http("llm/supply/hosts")["managers"]) == 2:
                        break
                except (OSError, AssertionError):
                    pass
                assert time.monotonic() < end
                time.sleep(1)
            http("me", issued, source="127.0.0.2", expected=503)
            assert cli()[0]["status"] == "completed"
            http("me", issued, source="127.0.0.2")
            assert cli()[0]["code"] == "NO_CHANGE" and pid() != previous
            assert pg.sql("select count(*) from llm.usage_calls").strip() == str(1000002 if scale else 2)
            print("PASS Messages JSON and SSE acceptance, traffic reopened and no duplicate inference")


if __name__ == "__main__":
    exercise(
        Path(sys.argv[1]),
        host=Path(sys.argv[2]).resolve() if len(sys.argv) > 2 else None,
        scale="--scale" in sys.argv,
    )
