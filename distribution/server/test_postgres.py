"""Private PG 17 cluster for Runtime proofs. Start inside the proof network namespace."""
import contextlib
import os
from pathlib import Path
import secrets
import shutil
import socket
import subprocess
import tempfile


class TestPostgres:
    __test__ = False

    def __init__(self):
        self.bin = Path(os.environ.get("XA_TEST_PG_BIN", "/usr/lib/postgresql/17/bin"))
        self.prefix = ["runuser", "-u", "postgres", "--"] if os.getuid() == 0 else []
        self._tmp = tempfile.TemporaryDirectory(prefix="xa-test-pg-", dir="/tmp")
        self.root = Path(self._tmp.name)
        self.data = self.root / "data"
        self.name = "test_" + secrets.token_hex(8)
        self._started = False
        if self.prefix:
            shutil.chown(self.root, user="postgres")
        with socket.socket() as sock:
            sock.bind(("127.0.0.1", 0))
            self.port = sock.getsockname()[1]

    def _run(self, name, *args, sql=None):
        return subprocess.run([*self.prefix, self.bin / name, *args], cwd=self.root,
                              input=sql, text=True, capture_output=True, timeout=45,
                              check=True, env={"PATH": os.environ["PATH"], "LC_ALL": "C"}).stdout

    def sql(self, sql, database=None):
        return self._run("psql", "-XAt", "-h", self.root, "-p", str(self.port),
                         "-U", "postgres", "-d", database or self.name, "-v", "ON_ERROR_STOP=1", sql=sql)

    def __enter__(self):
        try:
            self._run("initdb", "-D", self.data, "-U", "postgres", "-E", "UTF8",
                      "--locale=C", "--auth-local=trust", "--auth-host=scram-sha-256")
            self._run("pg_ctl", "-D", self.data, "-l", self.root / "server.log", "-w",
                      "-o", f"-p {self.port} -k {self.root} -h 127.0.0.1", "start")
            self._started = True
            assert self.sql("SHOW server_version_num;", "postgres").startswith("17")
            self.sql("CREATE ROLE xa_mass_owner NOLOGIN;", "postgres")
            for purpose in ("runtime", "migrator"):
                secret = secrets.token_hex(24)
                path = self.root / (purpose + ".password")
                path.write_text(secret)
                path.chmod(0o600)
                self.sql(f"CREATE ROLE xa_mass_{purpose} LOGIN PASSWORD '{secret}';", "postgres")
            self.sql(f"""GRANT xa_mass_owner TO xa_mass_migrator;
                CREATE DATABASE {self.name} OWNER xa_mass_owner;
                REVOKE ALL ON DATABASE {self.name} FROM PUBLIC;
                GRANT CONNECT ON DATABASE {self.name} TO xa_mass_migrator, xa_mass_runtime;
                """, "postgres")
            self.sql("REVOKE CREATE ON SCHEMA public FROM PUBLIC;")
            return self
        except BaseException:
            self.close()
            raise

    def new_database(self):
        name = "test_" + secrets.token_hex(8)
        self.sql(f"""CREATE DATABASE {name} OWNER xa_mass_owner;
            REVOKE ALL ON DATABASE {name} FROM PUBLIC;
            GRANT CONNECT ON DATABASE {name} TO xa_mass_migrator, xa_mass_runtime;
            """, "postgres")
        self.name = name

    def initialize(self, jar, scope, *, seed=None, batch=None, java="java", env=None):
        if not scope.startswith("test_"):
            raise ValueError("A test Redis scope is required")
        args = [java, "-jar", str(jar), "db", "init", str(seed or "development")]
        if batch is not None:
            args.append(str(batch))
        subprocess.run(args, env={**(env or os.environ), **self.environment(scope, "migrator")},
                       check=True, timeout=90)
        return self.environment(scope)

    def environment(self, scope, purpose="runtime"):
        return {
            "XA_MASS_DATABASE_URL": f"jdbc:postgresql://127.0.0.1:{self.port}/{self.name}",
            "XA_MASS_DATABASE_USERNAME": f"xa_mass_{purpose}",
            "XA_MASS_DATABASE_PASSWORD_FILE": str(self.root / (purpose + ".password")),
            "XA_MASS_DATABASE_DEPLOYMENT_ID": self.name,
            "XA_MASS_REDIS_SCOPE": scope,
        }

    @contextlib.contextmanager
    def lock_usage(self, *, projection=False):
        cmd = [*self.prefix, self.bin / "psql", "-XAtq", "-h", self.root, "-p", str(self.port),
               "-U", "postgres", "-d", self.name, "-v", "ON_ERROR_STOP=1"]
        with subprocess.Popen(cmd, cwd=self.root, stdin=subprocess.PIPE, stdout=subprocess.PIPE,
                              env={"PATH": os.environ["PATH"]}, text=True) as lock:
            lock_sql = ("LOCK TABLE llm.usage_user_day IN ACCESS EXCLUSIVE MODE" if projection
                        else "LOCK TABLE llm.usage_calls IN SHARE MODE")
            lock.stdin.write(f"BEGIN; {lock_sql}; SELECT 42;\n")
            lock.stdin.flush()
            if lock.stdout.readline().strip() != "42":
                raise RuntimeError("Failed to hold Usage writer lock")
            try:
                yield
            finally:
                lock.communicate("ROLLBACK;\n",timeout=5)

    def close(self):
        if self._started:
            self._run("pg_ctl", "-D", self.data, "-m", "fast", "-w", "stop")
            self._started = False
        self._tmp.cleanup()

    def __exit__(self, *_):
        self.close()


if __name__ == "__main__":
    import sys
    with TestPostgres() as cluster:
        cluster.sql("ALTER ROLE xa_mass_migrator CREATEDB;")
        env = {**os.environ, **cluster.environment(cluster.name),
               "XA_TEST_PG_MIGRATOR_FILE": str(cluster.root / "migrator.password")}
        if sys.argv[1:] == ["--serve"]:
            for key in ("XA_MASS_DATABASE_URL","XA_MASS_DATABASE_PASSWORD_FILE","XA_TEST_PG_MIGRATOR_FILE"):
                print(key+"="+env[key])
            print("", flush=True)
            sys.stdin.buffer.read()
        else:
            sys.exit(subprocess.run(sys.argv[1:], env=env).returncode)
