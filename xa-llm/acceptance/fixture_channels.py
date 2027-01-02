"""Use real channel review and personal authentication in the controlled Host proofs."""

from contextlib import contextmanager
import json
import subprocess

BASE = "/api/v1/llm"


def approve_file(api, run, user, command, directory):
    result = subprocess.check_output(
        command + ["--check", "--channel-review"], cwd=directory, stderr=subprocess.PIPE, timeout=30
    )
    summary = json.loads(result)
    path = BASE + "/supply/approvals"
    for local, review in summary["apiProviders"].items():
        revision = api.http(run.url, path)["revision"]
        api.http(
            run.url,
            path,
            dict(
                revision=revision,
                providerUserId=user,
                hostKey=summary["hostKey"],
                apiProvider=local,
                definitionId=review["definitionId"],
                review=review,
            ),
        )


def approve_host(host, user):
    command = [*host.java, "-jar", host.jar, "--config", host.write("worker.json", host.config)]
    approve_file(host.module, host.run, user, command, host.dir)


def text_protocols(mapping, endpoint=None):
    result = {"anthropic_messages": dict(addressMode="host", authentication="bearer", modelMapping=mapping),
              "openai_responses": dict(addressMode="host", authentication="bearer",
                                      modelMapping={model: "upstream/" + model for model in mapping})}
    if endpoint:
        result["anthropic_messages"]["endpoint"] = endpoint
        result["openai_responses"]["endpoint"] = endpoint.removesuffix("/messages") + "/responses"
    return result


def quota_key(api, run, witness, models, *, owner="root1", login=None, channel="metered", auth="bearer", protocols=None):
    """Both suppliers share the same eligible channel. Borrowing still uses real Worker selection."""

    def define(kind, name, **fields):
        path = BASE + "/supply/definitions"
        revision = api.http(run.url, path)["revision"]
        api.http(
            run.url,
            path + "/" + kind,
            dict(revision=revision, id=name, operation="create", **fields),
            expected=201,
        )

    define("model-providers", "fixture", displayName="Fixture")
    for model in models:
        define("models", model, modelProvider="fixture",
               aliases=run.aliases.get(model, []), defaultModel=model == models[0])
    route = dict(protocols=protocols) if protocols else dict(
        addressMode="host", authentication=auth, modelMapping={model: model for model in models})
    define("channels", channel, displayName=channel, **route)

    def save(**fields):
        path = BASE + "/consumption/groups"
        state = api.http(run.url, path)
        draft = dict(revision=state["revision"], definitionRevision=state["definitionRevision"], **fields)
        review = api.http(run.url, path + "/review", draft)
        api.http(run.url, path, dict(draft, confirmation=review["confirmation"]))

    save(
        group=dict(
            id="lab",
            name="Lab",
            description="",
            enabled=True,
            recommended=False,
            revision=0,
            channels={channel: dict(scope="selected", models=models)}, defaults={},
        )
    )
    save(userId=owner, groupId="lab")
    token = api.http(run.url, BASE + "/keys", dict(name="Metered", assignments={"fixture": channel},
                     authorization=api.http(run.url, BASE + "/consumption", key=login)["authorization"]), key=login)["token"]
    witness.add_credentials({"personal": token})
    return token


def metered_host(host, tag, endpoint, models, selected, count):
    channel = dict(
        definitionId="metered",
        definitionRevision=1,
        addressMode="host",
        endpoint=endpoint,
        authentication="bearer",
        modelMapping={m: m for m in models},
    )
    seat = dict(apiProvider="fake", models=list(selected), maxParallel=count, apiKeyFile="seat.key")
    host.config.update(
        hostKey="quota-" + tag,
        requireQualifiedChannels=True,
        apiProviders=dict(fake=channel),
        providers=dict(seat=seat),
    )
    approve_host(host, "provider")


@contextmanager
def release_session(args, work, markers, proof, runtime, *, reference=False, collect_redis_only=False):
    """Exercise the shipped Gateway as one non-admin group member and a separate Provider."""
    from standard_runtime import create_user, standard_runtime

    # Retain the release overlay's actual catalog and lease for the two-image run.
    with standard_runtime(args, work, markers, proof, runtime, qualified=True,
                          collect_redis_only=collect_redis_only) as (api, run, witness, gate, _):
        models = [model for model, _ in run.models]
        run.model_providers = dict.fromkeys(models, "fixture")
        run.login_key = create_user(api, run, witness, "consumer", projects=["chat"])
        supplier = create_user(api, run, witness, "provider", supply=True)
        run.consumer_key = quota_key(api, run, witness, models, owner="consumer", login=run.login_key,
                                     channel="qwen-host" if reference else "metered",
                                     auth="none" if reference else "bearer", protocols=getattr(args, "protocols", None))
        run.check_access(run.login_key, proof)
        api.http(run.url, BASE + "/v1/models", key=run.login_key, expected=403)
        listing = api.http(run.url, BASE + "/v1/models", key=run.consumer_key)
        if {m["id"] for m in listing["data"]} != set(models):
            raise ValueError("Group discovery differs from the approved models")
        proof.update(authenticationMode="provider", personalDiscovery=True)
        yield api, run, gate, supplier, witness
        run.check_businesses()
        proof["stage"] = "cleanup"
