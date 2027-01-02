"""Launch the isolated Java proof and its candidate Host. All protocol evidence belongs to Java."""
from argparse import Namespace
from contextlib import contextmanager, ExitStack
import json
import os
import secrets
import subprocess
import time

from candidate_host import CandidateHost, digest, stop_process
from standard_runtime import FIXTURE_MODEL
from fixture_channels import approve_host, release_session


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
                 ca=str(gate.ca_file),
                 model=model, input=marker, messagesCredential=token, **credentials))
    subprocess.run(["openssl", "pkcs12", "-export", "-inkey", gate.directory / "server.key",
                    "-in", gate.certificate, "-out", work / "origin.p12", "-passout", "pass:changeit"],
                   check=True, capture_output=True, timeout=15)
    (work / "origin.p12").chmod(0o600)
    trust = work / "installed-host/fixture.p12"
    env = {k: os.environ[k] for k in ("PATH", "JAVA_HOME", "LANG", "HOME", "DOCKER_CONTEXT", "DOCKER_HOST", "DOCKER_CONFIG") if k in os.environ}
    env["JAVA_OPTS"] = f'-Djavax.net.ssl.trustStore="{trust}" -Djavax.net.ssl.trustStorePassword=changeit'
    process = subprocess.Popen([launcher, "gateway-only", "--work-dir", work,
                                "--output", work / "result.json"], env=env, cwd=work,
                               stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
    try:
        port = wait_signal(process, work, "ready.json", run_id, 45)["port"]
        if type(port) is not int or not 0 < port < 65536:
            raise RuntimeError("Invalid fixture port")

        done = False

        def execute(*, workers=None, provision):
            nonlocal done
            if done:
                raise RuntimeError("Duplicate Java Messages workload")
            if deployment == "repair":
                private_json(work / "start.json", dict(runId=run_id, workers=workers))
            wait_signal(process, work, "responses.json", run_id, 180)
            supply = provision()
            private_json(work / "routes.json", dict(runId=run_id, **supply))
            wait_signal(process, work, "done.json", run_id, 180)
            done = True

        yield f"https://127.0.0.1:{port}/v1/messages", execute
        if not done:
            raise RuntimeError("Missing Java Messages workload")
        private_json(work / "sealed.json", dict(runId=run_id, cleaned=True, redis=result["redis"]))
        finished(process, work, result, run_id, deployment)
    except Exception:
        result["passed"] = False
        if (work / "result.json").is_file():
            result.update(receive(work / "result.json", run_id))
            result["passed"] = False
        raise
    finally:
        stop_process(process)


def responses_supply(api, run, witness, model, login, existing, credentials, workers):
    """Change only grants, preserving the consumer and all concurrent Host routes."""
    root = "/api/v1/llm"
    maker = api.http(run.url, root + "/supply/definitions")["actualModels"][model]["modelProvider"]
    policy = root + "/consumption/groups"
    channels = {c: dict(scope="selected", models=[model]) for c in ("responses", existing)}
    for change in (dict(group=dict(id="responses", name="Responses", description="", revision=0,
                                   enabled=True, recommended=False, channels=channels, defaults={})),
                   dict(userId="consumer", groupId="responses")):
        current = api.http(run.url, policy)
        body = dict(revision=current["revision"], definitionRevision=current["definitionRevision"], **change)
        review = api.http(run.url, policy + "/review", body)
        api.http(run.url, policy, dict(body, confirmation=review["confirmation"]))
    auth = api.http(run.url, root + "/consumption", key=login)["authorization"]
    token = api.http(run.url, root + "/keys", dict(name="Responses", assignments={maker: "responses"},
                     authorization=auth), key=login)["token"]
    witness.add_credentials({"responsesKey": token})
    return dict(token=token, credentials=credentials, workers={s: workers[s] for s in credentials})


def run_gateway(args, work, result, runtime, create_user):
    work = work.resolve()
    work.mkdir(mode=0o700)
    markers = {"input": secrets.token_hex(24), "messagesCredential": secrets.token_hex(28), "a3": secrets.token_hex(24)}
    selected = Namespace(**vars(args), model_targets=[(FIXTURE_MODEL, 1)])
    result.update(stage="environment", passed=False)
    with ExitStack() as checks:
        with release_session(selected, work, markers, result, runtime, collect_redis_only=True) as env:
            api, run, gate, supplier, witness = env
            denied = create_user(api, run, witness, "denied")
            host = CandidateHost(work, args.candidate_host, gate, supplier, {}, {}, api, run)
            result.update(hostJarSha256=digest(host.jar), authenticationMode="provider", stage="launch")
            endpoint, execute = checks.enter_context(native_origin(
                args, work, gate, "independent", markers["input"], markers["messagesCredential"], result,
                admin=api.key, login=run.login_key, consumer=run.consumer_key, denied=denied, supplier=supplier, invalid="invalid-" + secrets.token_hex(16)))
            host.config.update(hostKey="messages-proof", statusFile="messages-status.json", requireQualifiedChannels=True,
                    apiProviders=dict(origin=dict(definitionId="metered", definitionRevision=1, addressMode="host",
                        endpoint=endpoint, authentication="bearer", modelMapping={FIXTURE_MODEL: FIXTURE_MODEL})),
                    providers=dict(messages=dict(apiProvider="origin", models=[FIXTURE_MODEL], maxParallel=1,
                                                 apiKeyFile="upstream.key")))
            root = "/api/v1/llm/supply/definitions"
            mapping = {FIXTURE_MODEL: "upstream/" + FIXTURE_MODEL}
            api.http(run.url, root + "/channels", dict(operation="create", revision=api.http(run.url, root)["revision"],
                    id="responses", displayName="Responses", protocol="openai_responses", authentication="bearer",
                    addressMode="host", modelMapping=mapping), expected=201)
            host.config["apiProviders"]["responses"] = dict(definitionId="responses", definitionRevision=1,
                    addressMode="host", endpoint=endpoint.removesuffix("/messages") + "/responses",
                    authentication="bearer", modelMapping=mapping)
            host.config["providers"]["p3"] = dict(apiProvider="responses", models=[FIXTURE_MODEL],
                                                  maxParallel=1, apiKeyFile="responses.key")
            host.aliases = {"messages": ("msg",), "p3": ("a3",)}
            host.status = host.dir / "messages-status.json"
            for file, key in (("upstream.key", "messagesCredential"), ("responses.key", "a3")):
                with os.fdopen(os.open(host.dir / file, os.O_CREAT | os.O_EXCL | os.O_WRONLY, 0o600), "w") as stream:
                    stream.write(markers[key])
            approve_host(host, "provider")
            result["stage"] = "running"
            host.start_host()
            try:
                workers = host.connected(("msg", "a3"))
                execute(provision=lambda: responses_supply(api, run, witness, FIXTURE_MODEL,
                        run.login_key, "metered", {"a3": markers["a3"]}, workers))
            finally:
                host.stop()
            run.check_businesses()
            result["stage"] = "cleanup"
