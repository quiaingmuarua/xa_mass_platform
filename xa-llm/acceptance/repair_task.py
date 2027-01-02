"""Provision the two isolated suppliers. The Java consumer owns both native protocols and the verdict."""
from argparse import ArgumentParser, Namespace
from contextlib import ExitStack
import json
from pathlib import Path
import secrets
import subprocess
import sys
import tempfile
import traceback

from archives import runtime_inputs, verified_runtime
from fixture_channels import approve_host, text_protocols
from candidate_host import CandidateHost, digest
from coding_project import codex_session, project
from gateway_process import native_origin
from member_proof import create_member
from standard_runtime import create_user, standard_runtime

MODEL = "pagination-model"
API = "/api/v1/llm"
SEATS = {tag: {"p1": "x", "p2": "y"} for tag in ("a", "b")}


def codex_config(origin):
    # Exercise the workbench's dependency-free generator. No token enters argv or the TOML.
    source = Path(__file__).resolve().parents[1] / "web/src/resources/integration.ts"
    return subprocess.run([
        "node", "--experimental-strip-types", "--input-type=module", "-e",
        "const {codexConfig}=await import(process.argv[1]);"
        "process.stdout.write(codexConfig(process.argv[2], process.argv[3]))",
        source.as_uri(), origin + API, MODEL,
    ], check=True, text=True, capture_output=True, timeout=15).stdout


def provision(api, run, witness):
    def define(collection, name, **values):
        path = API + "/supply/definitions"
        revision = api.http(run.url, path)["revision"]
        api.http(run.url, path + "/" + collection, dict(revision=revision, operation="create", id=name, **values),
                 expected=201)

    define("model-providers", "example", displayName="Example")
    define("models", MODEL, modelProvider="example")
    # The remote Hosts adopt the full text subset. Neither can ever serve the video mapping.
    define("models", "film", modelProvider="example", kind="video")
    define("channels", "x", displayName="x", protocols={
        **text_protocols({MODEL: "x/" + MODEL}),
        "seedance": dict(addressMode="fixed", authentication="bearer",
                         endpoint="https://media.example.com/api/v3/contents/generations/tasks",
                         modelMapping={"film": "doubao-seedance-2-0-fast-260128"}),
    })
    define("channels", "y", displayName="y", addressMode="host", authentication="bearer",
           modelMapping={MODEL: "y/" + MODEL})
    user = create_member(api, run, witness)
    policy = API + "/consumption/groups"

    def save(**change):
        current = api.http(run.url, policy)
        body = dict(revision=current["revision"], definitionRevision=current["definitionRevision"], **change)
        review = api.http(run.url, policy + "/review", body)
        api.http(run.url, policy, dict(body, confirmation=review["confirmation"]))

    for channel in ("x", "y"):
        save(group=dict(id=channel, name=channel, revision=0, description="", enabled=True, recommended=False,
                        channels={c: dict(scope="selected", models=[MODEL])
                                  for c in (("x", "y") if channel == "x" else ("y",))}, defaults={}))
    save(userId="consumer", groupId="x")
    api.http(run.url, policy, key=user, expected=403)
    access = api.http(run.url, API + "/consumption", key=user)
    tokens = {channel: api.http(run.url, API + "/keys", dict(name=channel, authorization=access["authorization"],
               assignments={"example": channel}), key=user)["token"]
              for channel in ("x", "y")}
    witness.add_credentials(tokens)
    for token in tokens.values():
        discovered = api.http(run.url, API + "/v1/models", key=token)
        if [row["id"] for row in discovered["data"]] != [MODEL]:
            raise RuntimeError("Group discovery differs from the selected subset")
    return tokens, user


def capture_failure(run, workers, result):
    ids = list(workers.values())
    try:
        states = run.observe("/worker-groups/chat-workers/workers:scheduling-observe", ids)
        result["scheduling"] = {seat: states.get(worker) for seat, worker in workers.items()}
        result["connected"] = run.network_connected(ids)
    except Exception:
        # A failed observation must not replace the original failure or expose its body.
        result["observationIncomplete"] = True


def run_repair(args, work, result, runtime):
    work.mkdir(mode=0o700)
    project(work / "project")
    project(work / "codex-project")
    (work / "models.json").write_bytes((Path(__file__).with_name("codex") / "models.json").read_bytes())
    markers = {k: secrets.token_hex(24) for k in ("input", "tool", "answer", "session", "a1", "a2", "b1", "b2")}
    markers["source"] = "page_count(total: int, page_size: int)"
    # Both X seats and the alternate Y seat must remain Ready throughout the held Y request.
    catalog = {"enabled": True, "channel-id": "project-rpc-llm-repair",
               "member-creation-enabled": True, "candidate-count": sum(map(len, SEATS.values())) - 1}
    settings = Namespace(gateway_fixture=args.gateway_fixture, redis_image=args.redis_image, provider_affinity=True)
    with (ExitStack() as checks,
          standard_runtime(settings, work, markers, result, runtime, catalog=catalog) as env,
          ExitStack() as hosts):
        api, run, witness, gate, _ = env
        result["stage"] = "personal-keys"
        keys, login = provision(api, run, witness)
        suppliers = {tag: create_user(api, run, witness, "supplier" + tag, supply=True) for tag in SEATS}
        installed = {}
        for tag in SEATS:
            home = work if tag == "a" else work / "second"
            home.mkdir(exist_ok=True)
            host = CandidateHost(home, args.candidate_host, gate, suppliers[tag], {}, {}, api, run)
            hosts.callback(host.stop)
            installed[tag] = host
        result.update(stage="origins", hostJarSha256=digest(installed["a"].jar))
        client = hosts.enter_context(codex_session(args.codex_cli, work, gate))
        endpoint, execute = checks.enter_context(native_origin(
            args, work, gate, "repair", markers["input"], markers["a1"], result, model=MODEL,
            codexConfig=codex_config(gate.admin_url), **client, admin=api.key, login=login, consumer=keys["x"], alternate=keys["y"], markers=markers,
            python=sys.executable, judge=str(Path(__file__).with_name("coding_project.py").resolve())))
        workers = {}
        for tag, seats in SEATS.items():
            result["stage"] = "host-" + tag
            host = installed[tag]
            host_key = "repair-" + tag
            host.config.update(hostKey=host_key, providers={}, apiProviders={}, requireQualifiedChannels=True)
            host.aliases = {}
            for provider, channel in seats.items():
                seat = tag + provider[-1]
                host.aliases[provider] = (seat,)
                protocols = text_protocols({MODEL: channel + "/" + MODEL}, endpoint)
                if channel == "y":
                    del protocols["openai_responses"]
                host.config["apiProviders"][channel] = dict(
                    definitionId=channel, definitionRevision=1, protocols=protocols)
                key = host.dir / (seat + ".key")
                key.write_text(markers[seat])
                key.chmod(0o600)
                host.config["providers"][provider] = dict(apiProvider=channel, apiKeyFile=key.name,
                                                         maxParallel=1, usageType="pay-as-you-go")
            approve_host(host, "supplier" + tag)
            host.start_host()
            workers.update(host.connected(tuple(tag + p[-1] for p in seats)))
        result["stage"] = "consumer"
        try:
            execute(workers=workers)
        except (RuntimeError, TimeoutError):
            # native_origin reads the verdict during outer teardown, after both Hosts
            # have stopped. Capture a separate failure-time snapshot while they live.
            capture_failure(run, workers, result)
            raise
        run.check_businesses()
        if not all(host.processes[0].poll() is None for host in installed.values()):
            raise RuntimeError("Supplier stopped during repair")


if __name__ == "__main__":
    parser = ArgumentParser(description=__doc__)
    runtime_inputs(parser)
    for name in ("codex-cli", "gateway-cli", "gateway-fixture", "candidate-host", "output"):
        parser.add_argument("--" + name, type=Path, required=True)
    parser.add_argument("--commit")
    parser.add_argument("--version")
    parser.add_argument("--redis-image", default="redis:7.4.10")
    args = parser.parse_args()
    args.output.parent.mkdir(parents=True, exist_ok=True)
    proof = {"passed": False, "stage": "verify-runtime", "redis": {}}
    try:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp).resolve()
            run_repair(args, root / "repair", proof, verified_runtime(args, root / "runtime"))
    except Exception as error:
        proof["passed"] = False
        proof.setdefault("failure", type(error).__name__)
        # Fixture exceptions may contain secrets. Retain only code locations.
        proof["frames"] = [f"{Path(f.filename).name}:{f.lineno}"
                           for f in traceback.extract_tb(error.__traceback__)[-4:]]
        raise SystemExit(f"Repair failed at {proof['stage']} ({proof['failure']})") from None
    finally:
        args.output.write_text(json.dumps(proof, indent=2) + "\n")
