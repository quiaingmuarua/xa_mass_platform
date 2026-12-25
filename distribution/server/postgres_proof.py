"""PG 17 ownership loss, cold restart and recovery. No existing cluster is modified."""
from contextlib import contextmanager
import json
import os
from pathlib import Path
import socket
import subprocess
import sys
import time
import urllib.request
from test_postgres import TestPostgres


def proof(jar, logs):
    root = Path(__file__).resolve().parents[2]
    seed = root / "server_jvm/src/main/resources/users/development-directory.json"
    logs.mkdir(parents=True, exist_ok=True)
    java = ["java", "-Xmx512m", "-jar", str(jar.resolve())]
    with socket.socket() as sock:
        sock.bind(("127.0.0.1", 0))
        port = sock.getsockname()[1]

    with TestPostgres() as pg:
        scope = pg.name
        env = {**os.environ, **pg.environment(scope), "XA_MASS_REDIS_URL": "redis://127.0.0.1:6379/15"}
        admin = {**env, **pg.environment(scope, "migrator")}
        server = [*java, f"--server.port={port}", "--xa.mass.worker-provider.group-id=sample"]

        def check(name, cmd, variables, success=True):
            log = logs / (name + ".log")
            with log.open("w") as out:
                result = subprocess.run(cmd, stdout=out, stderr=subprocess.STDOUT, env=variables,
                                        timeout=45, cwd=pg.root)
            if (result.returncode == 0) != success:
                raise RuntimeError(f"{name} unexpected exit {result.returncode}, see {log}")
            print(name, "OK", flush=True)

        def request(path, key="xak_dev_1000", data=None, method=None):
            req = urllib.request.Request(f"http://127.0.0.1:{port}/api/v1/" + path,
                                         method=method, data=None if data is None else json.dumps(data).encode(),
                                         headers={"Authorization": "Bearer " + key, "Content-Type": "application/json"})
            with urllib.request.urlopen(req, timeout=3) as response:
                return json.load(response)

        @contextmanager
        def running(name):
            log = logs / (name + ".log")
            with log.open("w") as out:
                runtime = subprocess.Popen(server, stdout=out, stderr=subprocess.STDOUT, env=env, cwd=pg.root)
                try:
                    deadline = time.monotonic() + 45
                    while runtime.poll() is None and time.monotonic() < deadline:
                        try:
                            assert request("me")["userId"] == "1000"
                            break
                        except OSError:
                            time.sleep(.3)
                    else:
                        raise RuntimeError(f"Runtime startup failed, see {log}")
                    yield runtime
                finally:
                    if runtime.poll() is None:
                        runtime.terminate()
                        try:
                            runtime.wait(timeout=25)
                        except subprocess.TimeoutExpired:
                            runtime.kill()
                            runtime.wait()
                            raise

        try:
            check("init", [*java, "db", "init", str(seed)], admin)
            check("no-reseed", [*java, "db", "init", str(seed)], admin, False)
            assert pg.sql("SELECT has_schema_privilege('xa_mass_runtime','platform','CREATE');").strip() == "f"
            with running("first"):
                request("users", data={"userId": "1321", "displayName": "PG Proof", "role": "operator",
                                       "projectIds": []})
                request("users/1321/worker-groups", data={"workerGroupIds": ["sample"]}, method="PUT")
                key = request("users/1321/access-key", data={})["accessKey"]
                assert request("me", key)["userId"] == "1321"
                check("duplicate", server, env, False)
            check("wrong-scope", server, {**env, "XA_MASS_REDIS_SCOPE": scope + "_other"}, False)
            with running("restart") as process:
                assert request("me", key)["workerGroupIds"] == ["sample"]
                run_id = pg.sql("SELECT run_id FROM platform.deployment;").strip()
                assert pg.sql("SELECT pg_terminate_backend(pid) FROM pg_locks WHERE locktype='advisory' "
                              "AND objid=1480674643 AND granted;").strip() == "t"
                process.wait(timeout=20)
            check("no-takeover", server, env, False)
            check("reconcile", [*java, "db", "release", run_id], admin)
            dump = pg.root / "data.dump"
            pg._run("pg_dump", "-Fc", "-h", pg.root, "-p", str(pg.port), "-U", "postgres",
                    "-f", dump, pg.name)
            restored = pg.name + "_restored"
            pg.sql(f"CREATE DATABASE {restored} OWNER xa_mass_owner;", "postgres")
            pg._run("pg_restore", "--exit-on-error", "-h", pg.root, "-p", str(pg.port), "-U", "postgres",
                    "-d", restored, dump)
            env["XA_MASS_DATABASE_URL"] += "_restored"
            with running("restored"):
                assert request("me", key)["userId"] == "1321"
            print("original access key, clean restart, ownership loss and restored login OK")
        finally:
            cli = ["redis-cli", "-h", "127.0.0.1", "-p", "6379", "-n", "15"]
            keys = subprocess.check_output([*cli, "--scan", "--pattern", f"xa_mass:{scope}:*"]).splitlines()
            for start in range(0, len(keys), 100):
                subprocess.run([*cli, "UNLINK", *keys[start:start+100]], check=True, stdout=subprocess.DEVNULL)


if __name__ == "__main__":
    proof(Path(sys.argv[1]), Path(sys.argv[2]))
