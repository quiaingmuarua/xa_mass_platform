"""Provision the two isolated suppliers. The Java consumer owns all seven requests and the verdict."""
from argparse import Namespace
from contextlib import ExitStack
import secrets
import sys
from pathlib import Path

from candidate_host import CandidateHost, digest
from coding_project import project
from gateway_process import native_origin
from standard_runtime import create_user, standard_runtime

MODEL = "pagination-model"
API = "/api/v1/llm"
SEATS = {"a": {"p1": "x"}, "b": {"p1": "x", "p2": "y"}}


def provision(api, run, witness):
    def define(kind, name, **values):
        path = API + "/supply/definitions"
        revision = api.http(run.url, path)["revision"]
        api.http(run.url, path + "/" + kind, dict(revision=revision, operation="create", id=name, **values),
                 expected=201)

    define("model-providers", "example", displayName="Example")
    define("models", MODEL, modelProvider="example")
    for channel in ("x", "y"):
        define("channels", channel, displayName=channel, addressMode="host", authentication="bearer",
               modelMapping={MODEL: MODEL})
    user = create_user(api, run, witness, "consumer", projects=["chat"])
    api.http(run.url, API + "/consumption/grants/consumer", dict(revision=0, channels=["x", "y"]))
    tokens = {channel: api.http(run.url, API + "/keys", dict(name=channel, assignments=dict(example=channel)),
                                key=user)["token"] for channel in ("x", "y")}
    witness.add_credentials(tokens)
    return tokens


def run_repair(args, work, result, runtime):
    work.mkdir(mode=0o700)
    project(work / "project")
    markers = {k: secrets.token_hex(24) for k in ("input", "tool", "answer", "session", "a1", "b1", "b2")}
    markers["source"] = "page_count(total: int, page_size: int)"
    # Match the refill target to this fixture's three seats. A permanent shortage exercises
    # aged candidate recycling even when both X providers are idle.
    catalog = {"enabled": True, "channel-id": "project-rpc-llm-repair",
               "candidate-count": sum(len(instances) for instances in SEATS.values()),
               "default-model": MODEL, "models": [{"id": MODEL}]}
    settings = Namespace(gateway_fixture=args.gateway_fixture, redis_image=args.redis_image, provider_affinity=True)
    with (ExitStack() as checks,
          standard_runtime(settings, work, markers, result, runtime, catalog=catalog, personal=True) as env,
          ExitStack() as hosts):
        api, run, witness, gate, _ = env
        result["stage"] = "personal-keys"
        keys = provision(api, run, witness)
        suppliers = {tag: create_user(api, run, witness, "supplier" + tag, supply=True) for tag in SEATS}
        installed = {}
        for tag in SEATS:
            home = work if tag == "a" else work / "second"
            home.mkdir(exist_ok=True)
            host = CandidateHost(home, args.candidate_host, gate, suppliers[tag], {}, {}, api, run)
            hosts.callback(host.stop)
            installed[tag] = host
        result.update(stage="origins", hostJarSha256=digest(installed["a"].jar))
        endpoint, execute = checks.enter_context(native_origin(
            args, work, gate, "repair", markers["input"], markers["a1"], result, model=MODEL,
            admin=api.key, consumer=keys["x"], alternate=keys["y"], markers=markers,
            python=sys.executable, judge=str(Path(__file__).with_name("coding_project.py").resolve())))
        workers = {}
        for tag, seats in SEATS.items():
            result["stage"] = "host-" + tag
            host = installed[tag]
            host_key = "repair-" + tag
            host.config.update(hostKey=host_key, providers={}, apiProviders={})
            host.aliases = {}
            for provider, channel in seats.items():
                seat = tag + provider[-1]
                host.aliases[provider] = (seat,)
                api.http(run.url, API + "/supply/approvals",
                         dict(revision=len(workers) + len(host.config["providers"]), providerUserId="supplier" + tag,
                              hostKey=host_key, apiProvider=channel, definitionId=channel))
                host.config["apiProviders"][channel] = dict(endpoint=endpoint, authentication="bearer",
                        modelMapping={MODEL: MODEL}, definitionId=channel, definitionRevision=1)
                key = host.dir / (seat + ".key")
                key.write_text(markers[seat])
                key.chmod(0o600)
                host.config["providers"][provider] = dict(models=[MODEL], apiProvider=channel, apiKeyFile=key.name,
                                                         maxParallel=1, usageType="pay-as-you-go")
            host.start("-jar", host.jar, "--config", host.write("worker.json", host.config))
            workers.update(host.connected(tuple(tag + p[-1] for p in seats)))
        result["stage"] = "consumer"
        try:
            execute(workers=workers)
        except RuntimeError:
            if result.get("failure") == "ready_timeout":
                states = run.observe("/worker-groups/chat-workers/workers:scheduling-observe", list(workers.values()))
                result["scheduling"] = {s: states.get(w) for s, w in workers.items()}
                result["connected"] = run.network_connected(list(workers.values()))
            raise
        run.check_businesses()
        if not all(host.processes[0].poll() is None for host in installed.values()):
            raise RuntimeError("Supplier stopped during repair")
