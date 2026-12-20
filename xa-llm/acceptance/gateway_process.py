"""Launch the isolated Java proof and its candidate Host. All protocol evidence belongs to Java."""
import json
import os
import secrets
import subprocess
import time

from candidate_host import CandidateHost, digest, stop_process
from standard_runtime import standard_runtime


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


def finished(process, work, result, run_id):
    code = process.wait(timeout=20)
    proof = receive(work / "result.json", run_id)
    result.update(proof)
    if code != 0 or proof.get("passed") is not True or proof.get("stage") != "complete":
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


def run_gateway(args, work, result, runtime, create_user):
    launcher = args.gateway_cli.resolve(strict=True)
    work = work.resolve()
    work.mkdir(mode=0o700)
    run_id = secrets.token_hex(16)
    markers = {"input": secrets.token_hex(24), "messagesCredential": secrets.token_hex(28)}
    (model_id, _), = args.model_targets
    process = None
    result.update(stage="environment", passed=False)
    try:
        with standard_runtime(args, work, markers, result, runtime, collect_redis_only=True) as env:
            api, run, witness, gate, _ = env
            consumer = create_user(api, run, witness, "consumer", projects=["chat"])
            denied = create_user(api, run, witness, "denied")
            supplier = create_user(api, run, witness, "provider", supply=True)
            run.check_access(consumer, result)
            host = CandidateHost(work, args.candidate_host, gate, supplier, {}, {}, api, run)
            result.update(hostJarSha256=digest(host.jar), authenticationMode="provider", stage="launch")
            private_json(work / "input.json", dict(markers, runId=run_id, model=model_id, url=run.url,
                         admin=api.key, consumer=consumer, denied=denied, supplier=supplier,
                         invalid="invalid-" + secrets.token_hex(16)))
            subprocess.run(["openssl", "pkcs12", "-export", "-inkey", gate.directory / "server.key",
                            "-in", gate.certificate, "-out", work / "origin.p12", "-passout", "pass:changeit"],
                           check=True, capture_output=True, timeout=15)
            (work / "origin.p12").chmod(0o600)
            # Supply only the ephemeral fixture CA, not the developer's SDK environment.
            cli_env = dict(run.environment, JAVA_OPTS='-Djavax.net.ssl.trustStore="' + str(host.dir / "fixture.p12")
                           + '" -Djavax.net.ssl.trustStorePassword=changeit')
            process = subprocess.Popen([launcher, "gateway-only", "--work-dir", work,
                                        "--output", work / "result.json"], env=cli_env, cwd=work,
                                       stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
            port = wait_signal(process, work, "ready.json", run_id, 45)["port"]
            if type(port) is not int or not 0 < port < 65536:
                raise RuntimeError("Invalid fixture port")
            config = dict(hostKey="messages-proof", runtimeApiBaseUrl=gate.worker_url,
                          statusFile="messages-status.json", providerAccessKeyFile="provider.key",
                          providers={"messages": dict(endpoint=f"https://127.0.0.1:{port}/v1/messages",
                                                      models=[model_id], maxParallel=1, apiKeyFile="upstream.key",
                                                      authentication="bearer")})
            key = host.dir / "upstream.key"
            with os.fdopen(os.open(key, os.O_CREAT | os.O_EXCL | os.O_WRONLY, 0o600), "w") as stream:
                stream.write(markers["messagesCredential"])
            result["stage"] = "running"
            command = [*host.java, "-jar", host.jar, "--config", host.write("messages.json", config)]
            with host.log.open("ab") as log, subprocess.Popen(command, cwd=host.dir, env=run.environment,
                    stdout=log, stderr=subprocess.STDOUT) as child:
                try:
                    wait_signal(process, work, "done.json", run_id, 180, child)
                finally:
                    stop_process(child)
            run.check_businesses()
            result["stage"] = "cleanup"
        private_json(work / "sealed.json", dict(runId=run_id, cleaned=True, redis=result["redis"]))
        finished(process, work, result, run_id)
    except Exception:
        if (work / "result.json").is_file():
            result.update(receive(work / "result.json", run_id))
        result["passed"] = False
        raise
    finally:
        if process is not None:
            stop_process(process)
