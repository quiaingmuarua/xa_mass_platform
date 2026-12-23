"""Use real channel review and personal authentication in the controlled Host proofs."""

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


def quota_key(api, run, witness, models):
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
        define("models", model, modelProvider="fixture")
    define(
        "channels",
        "metered",
        displayName="Metered",
        addressMode="host",
        authentication="bearer",
        modelMapping={model: model for model in models},
    )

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
            routes=dict(fixture=dict(channel="metered", models=models)),
        )
    )
    save(userId="root1", groupId="lab")
    token = api.http(run.url, BASE + "/keys", dict(name="Metered"))["token"]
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
