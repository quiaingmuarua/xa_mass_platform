"""One disposable JVM. This file also runs from stdin on the trusted supply machine."""
import base64
import hashlib
import http.client
import json
import os
from pathlib import Path
import re
import select
import shutil
import subprocess
import sys
import tempfile
import time
import zipfile

# Immutable release 481342537. Neither supplied sidecars nor an unpacked SDK can choose these pins.
VERSION = "4.22.0"
COMMIT = "7c40b5993b0cef298209e34e59b27c2ad2e7737a"
ZIP_SHA = {
    "server-runtime": "52aeaa1af95a6ab9cdaebfa75022fdc037b0df93a340a4b5b955a8145f26bc0d",
    "worker-sdk": "d6acf9dcff53606fa4224d7b9dec599a7a7bb7f7ac0f9a7306c49aeb3dbba683",
    "llm-worker-host": "125743fdfadda733b08e0fcb355a8579dc9821ba9f8754fee12d8902ab70173b",
}
HOST_JAR = "79a3e6ec9ab33a29da6d802b600f5d04a0f4bd1e0eb7c4881d2f3b1525bada1e"
RUNTIME_JAR = "07136ffc6532d5580913b842738f27c99765a61576d0f0866971f464e3d3d22f"
HOST = "llm-lab-direct-acceptance"
MODELS = {"deepseek-tools": "deepseek-flash", "claude-code": "claude-haiku-5-5"}
SUPPLY = {
    "deepseek-direct": ("deepseek-tools", 2, "api.deepseek.com", "/anthropic/v1/messages", "deepseek.key"),
    "opencode-go-direct": ("claude-code", 1, "opencode.ai", "/inference/go/anthropic/v1/messages", "opencode-go.key"),
}


def check(condition, message):
    if not condition:
        raise ValueError(message)


def eligibility(case, token):
    def query(path, authenticated=True):
        conn = http.client.HTTPSConnection(origin, timeout=16)
        try:
            headers = {"Authorization": "Bearer " + token} if authenticated else {}
            conn.request("GET", path, headers=headers)
            response = conn.getresponse()
            check(response.status == 200, f"Account check returned {response.status}")
            return json.load(response)
        finally:
            conn.close()

    if case == "deepseek-tools":
        origin = "api.deepseek.com"
        models = query("/models")
        check(query("/user/balance").get("is_available") is True, "DeepSeek unavailable")
    else:
        origin = "opencode.ai"
        models = query("/inference/go/v1/models", False)
        limits = query("/inference/go/v1/usage")["usage"]
        check(all(limits[k]["status"] == "ok" and 0 <= limits[k]["percent"] < 100
                  for k in ("rolling", "weekly", "monthly")), "Go allowance unavailable")
    check(MODELS[case] in {entry["id"] for entry in models["data"]}, "Model absent")


def report(**values):
    print(json.dumps(values), flush=True)


def serve(work, data, live):
    jar = work / "llm-worker.jar"
    if "candidateJar" in data:
        check((data.get("pi") and data["case"] == "claude-code" and not data.get("flashOnly"))
              or (not data.get("pi") and data["case"] == "deepseek-tools" and data.get("flashOnly")),
              "Candidate Host scope")
        jar.write_bytes(base64.b64decode(data["archive"], validate=True))
        check(hashlib.sha256(jar.read_bytes()).hexdigest() == data["candidateJar"], "Candidate executable")
    else:
        archive = work / "host.zip"
        archive.write_bytes(base64.b64decode(data["archive"], validate=True))
        check(hashlib.sha256(archive.read_bytes()).hexdigest() == ZIP_SHA["llm-worker-host"], "Host archive")
        with zipfile.ZipFile(archive) as z:
            jar.write_bytes(z.read(f"xa-mass-llm-worker-host-{VERSION}/llm-worker.jar"))
        check(hashlib.sha256(jar.read_bytes()).hexdigest() == HOST_JAR, "Host executable")
    port = int(data["port"])
    config = dict(hostKey=HOST, statusFile="status.json", runtimeApiBaseUrl=f"https://127.0.0.1:{port}",
                  providerAccessKeyFile="runtime.key", providers={})
    (work / "runtime.key").write_text(data["supplier"])
    tokens = [data["supplier"]]
    for name, (case, count, domain, path, filename) in SUPPLY.items():
        if data.get("pi") and case != "claude-code":
            continue
        if data.get("flashOnly") and case != "deepseek-tools":
            continue
        endpoint = f"https://{domain}{path}"
        if live:
            key = Path("/etc/xa-mass-llm-worker/credentials") / filename
            check(key.resolve() == key and key.is_file() and key.stat().st_size <= 4096, "Unsafe credential file")
        else:
            endpoint = data["fixture"]
            key = work / filename
            key.write_text(data["fixtureKey"])
        token = key.read_text().removesuffix("\n")
        check(re.fullmatch(r"[!-~]+", token), "Credential format")
        tokens.append(token)
        config["providers"][name] = dict(endpoint=endpoint, models=[MODELS[case]], maxParallel=count,
                                         authentication="bearer", apiKeyFile=str(key), awaitHealth=False)
    if live:
        check(len(set(tokens)) == 1 + len(config["providers"]), "Credentials must be independent")
        eligibility(data["case"], tokens[1 if data.get("pi") or data["case"] == "deepseek-tools" else 2])

    java = Path(shutil.which("java")).resolve()
    trust = work / "trust"
    shutil.copyfile(java.parents[1] / "lib/security/cacerts", trust)
    (work / "ca.pem").write_text(data["ca"])
    (work / "worker.json").write_text(json.dumps(config))
    with (work / "host.log").open("wb") as log:
        args = dict(cwd=work, stdin=subprocess.DEVNULL, stdout=log, stderr=subprocess.STDOUT,
                    env={"PATH": os.environ["PATH"], "HOME": str(work)})
        subprocess.run([java.with_name("keytool"), "-importcert", "-noprompt", "-alias", "coding-acceptance",
                        "-file", "ca.pem", "-keystore", trust, "-storepass", "changeit"],
                       timeout=20, check=True, **args)
        cmd = [java, "-XX:ActiveProcessorCount=2", "-Xmx192m", f"-Djavax.net.ssl.trustStore={trust}",
               "-Djavax.net.ssl.trustStorePassword=changeit", "-jar", jar, "--config", "worker.json"]
        subprocess.run([*cmd, "--check"], timeout=20, check=True, **args)
        with subprocess.Popen(cmd, **args) as process:
            try:
                start = time.monotonic()
                status = work / "status.json"
                while time.monotonic() - start < 60:
                    check(process.poll() is None, "Temporary JVM exited")
                    if status.exists():
                        rows = json.loads(status.read_text())["replicas"]
                        count = sum(p["maxParallel"] for p in config["providers"].values())
                        if len(rows) == count and all(r["state"] == "socket_open" and r["workerId"] for r in rows):
                            break
                    time.sleep(.2)
                else:
                    raise TimeoutError("Registration")
                report(replicas=[{k: r[k] for k in ("workerId", "models", "provider", "ordinal")} for r in rows])
                check(select.select([sys.stdin], [], [], 3000 if data.get("flashOnly") else 720)[0], "Controller timeout")
                check(process.poll() is None, "Lost Host")
            finally:
                process.terminate()
                try:
                    process.wait(timeout=15)
                except subprocess.TimeoutExpired:
                    process.kill()
                    raise
    check(not any(t.encode() in (work / "host.log").read_bytes() for t in tokens), "Host log exposure")


def main(live):
    os.umask(0o077)
    directory = None
    try:
        if live:
            import pwd
            check(pwd.getpwuid(os.getuid()).pw_name == "xa-mass-llm", "Wrong service user")
        with tempfile.TemporaryDirectory(prefix="llm-direct-") as tmp:
            directory = Path(tmp)
            serve(directory, json.loads(sys.stdin.readline()), live)
    except BaseException as e:
        report(error=type(e).__name__)
        raise SystemExit(1) from None
    finally:
        report(removed=directory is not None and not directory.exists())


if __name__ == "__main__":
    main(live=sys.argv[1:] != ["--fixture"])
