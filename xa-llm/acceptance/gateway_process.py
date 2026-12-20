"""Launch the isolated Java proof and its candidate Host. All protocol evidence belongs to Java."""
from argparse import Namespace
from contextlib import contextmanager, ExitStack
import json
import os
import secrets
import subprocess
import time

from candidate_host import CandidateHost, digest, stop_process
from standard_runtime import FIXTURE_MODEL, standard_runtime


def private_json(path, data):
    tmp = path.with_suffix(".tmp")
    with os.fdopen(os.open(tmp, os.O_CREAT | os.O_EXCL | os.O_WRONLY, 0o600), "w") as stream:
        json.dump(data, stream)
    tmp.replace(path)


def receive(path, run_id):
    value = json.loads(path.read_text())
    if value.get("runId") != run_id:
        raise RuntimeError("Unrelated gateway proof signal")
    return value


def finished(process, work, result, run_id, deployment):
    code = process.wait(timeout=20)
    proof = receive(work / "result.json", run_id)
    result.update(proof)
    messages = proof.get("messages", {})
    if (code != 0 or proof.get("passed") is not True or proof.get("stage") != "complete"
            or proof.get("cleanup") is not True or messages.get("deployment") != deployment
            or messages.get("stage") != "complete"):
        result["passed"] = False
        raise RuntimeError("Java gateway proof did not pass")


def wait_signal(process, work, name, run_id, timeout, host=None):
    deadline = time.monotonic() + timeout
    path = work / name
    while time.monotonic() < deadline:
        if process.poll() is not None:
            raise RuntimeError("Java proof exited before handoff")
        if host is not None and host.poll() is not None:
            raise RuntimeError("Gateway Host exited before handoff")
        if path.is_file():
            return receive(path, run_id)
        time.sleep(.05)
    raise TimeoutError("Gateway proof handoff timeout")


@contextmanager
def native_origin(args, work, gate, deployment, marker, token, result, *, model=FIXTURE_MODEL, **credentials):
    """Register on the outer stack so the CLI can observe the whole Runtime lifetime."""
    launcher = args.gateway_cli.resolve(strict=True)
    work = work.resolve()
    run_id = secrets.token_hex(16)
    private_json(work / "input.json", dict(runId=run_id, deployment=deployment, url=gate.admin_url,
                 model=model, input=marker, messagesCredential=token, **credentials))
    subprocess.run(["openssl", "pkcs12", "-export", "-inkey", gate.directory / "server.key",
                    "-in", gate.certificate, "-out", work / "origin.p12", "-passout", "pass:changeit"],
                   check=True, capture_output=True, timeout=15)
    (work / "origin.p12").chmod(0o600)
    trust = work / ("origins.p12" if deployment == "builtin" else "installed-host/fixture.p12")
    env = {k: os.environ[k] for k in ("PATH", "JAVA_HOME", "LANG", "HOME", "DOCKER_CONTEXT", "DOCKER_HOST", "DOCKER_CONFIG") if k in os.environ}
    env["JAVA_OPTS"] = f'-Djavax.net.ssl.trustStore="{trust}" -Djavax.net.ssl.trustStorePassword=changeit'
    process = subprocess.Popen([launcher, "gateway-only", "--work-dir", work,
                                "--output", work / "result.json"], env=env, cwd=work,
                               stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
    proof = result if deployment in ("independent", "repair") else {}
    try:
        port = wait_signal(process, work, "ready.json", run_id, 45)["port"]
        if type(port) is not int or not 0 < port < 65536:
            raise RuntimeError("Invalid fixture port")

        done = False

        def execute(*, host=None, worker=None, api=None, consumer=None, workers=None):
            nonlocal done
            if done:
                raise RuntimeError("Duplicate Java Messages workload")
            if deployment == "repair":
                private_json(work / "start.json", dict(runId=run_id, workers=workers))
            elif deployment != "independent":
                private_json(work / "start.json", dict(runId=run_id, workerId=worker, admin=api.key, consumer=consumer))
            wait_signal(process, work, "done.json", run_id, 180, host)
            done = True

        yield f"https://127.0.0.1:{port}/v1/messages", execute
        if not done:
            raise RuntimeError("Missing Java Messages workload")
        private_json(work / "sealed.json", dict(runId=run_id, cleaned=True, redis=result["redis"]))
        finished(process, work, proof, run_id, deployment)
    except Exception:
        result["passed"] = False
        if (work / "result.json").is_file():
            proof.update(receive(work / "result.json", run_id))
            proof["passed"] = False
        raise
    finally:
        stop_process(process)
        if deployment in ("builtin", "mixed"):
            key = "native" if deployment == "builtin" else "messages"
            result[key] = dict(proof.get("messages", {}), cleanup=proof.get("cleanup", False))
            if deployment == "mixed":
                result[key]["sameJvm"] = proof.get("passed") is True and proof.get("cleanup") is True
            if "failure" in proof:
                result[key]["failure"] = proof["failure"]


def run_gateway(args, work, result, runtime, create_user):
    work = work.resolve()
    work.mkdir(mode=0o700)
    markers = {"input": secrets.token_hex(24), "messagesCredential": secrets.token_hex(28)}
    selected = Namespace(**vars(args), model_targets=[(FIXTURE_MODEL, 1)])
    result.update(stage="environment", passed=False)
    with ExitStack() as checks:
        with standard_runtime(selected, work, markers, result, runtime, collect_redis_only=True) as env:
            api, run, witness, gate, _ = env
            consumer = create_user(api, run, witness, "consumer", projects=["chat"])
            denied = create_user(api, run, witness, "denied")
            supplier = create_user(api, run, witness, "provider", supply=True)
            run.check_access(consumer, result)
            host = CandidateHost(work, args.candidate_host, gate, supplier, {}, {}, api, run)
            result.update(hostJarSha256=digest(host.jar), authenticationMode="provider", stage="launch")
            endpoint, execute = checks.enter_context(native_origin(
                args, work, gate, "independent", markers["input"], markers["messagesCredential"], result,
                admin=api.key, consumer=consumer, denied=denied, supplier=supplier, invalid="invalid-" + secrets.token_hex(16)))
            config = dict(hostKey="messages-proof", runtimeApiBaseUrl=gate.worker_url,
                          statusFile="messages-status.json", providerAccessKeyFile="provider.key",
                          providers={"messages": dict(endpoint=endpoint, models=[FIXTURE_MODEL], maxParallel=1,
                                                      apiKeyFile="upstream.key", authentication="bearer")})
            key = host.dir / "upstream.key"
            with os.fdopen(os.open(key, os.O_CREAT | os.O_EXCL | os.O_WRONLY, 0o600), "w") as stream:
                stream.write(markers["messagesCredential"])
            result["stage"] = "running"
            command = [*host.java, "-jar", host.jar, "--config", host.write("messages.json", config)]
            with host.log.open("ab") as log, subprocess.Popen(command, cwd=host.dir, env=run.environment,
                    stdout=log, stderr=subprocess.STDOUT) as child:
                try:
                    execute(host=child)
                finally:
                    stop_process(child)
            run.check_businesses()
            result["stage"] = "cleanup"
