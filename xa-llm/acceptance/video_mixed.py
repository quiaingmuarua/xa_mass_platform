"""Mixed chat/video capacity study using the regular ingress and built-in workers. No live supplier."""

from decimal import Decimal
from uuid import uuid4
from collections import Counter
from concurrent.futures import ThreadPoolExecutor
import json
import math
import threading
import time

from archives import require
from operator_journey.client import BASE, SUPPLY
from sdk_evidence import client

POLICY = "/api/v1/pools/chat-model-target/worker-groups/chat-workers/refill-policy"
CHAT = "synthetic-chat"


def prepare(change, admin, origin, host, video_models, accounts, stock):
    change.define("model-providers", "words", displayName="Text")
    change.define("models", CHAT, modelProvider="words", codingOnly=False, aliases=[], defaultModel=True)
    change.define(
        "channels",
        "text",
        displayName="Text",
        addressMode="fixed",
        authentication="bearer",
        endpoint="https://" + host + "/v1/messages",
        modelMapping={CHAT: CHAT},
    )
    change.edit("/channels/reference", id="text", definitionId="text", definitionRevision=1)
    change.edit(
        "/instances",
        id="messages",
        apiProvider="text",
        models=[CHAT],
        maxParallel=100,
        apiKey=origin.secrets["chat"],
    )
    change.edit("/instances/messages/enable")
    for i in range(1, accounts):
        seat = "seat" + str(i)
        change.edit(
            "/instances",
            id=seat,
            apiProvider="film",
            models=video_models,
            maxParallel=1,
            apiKey=origin.secrets[seat],
        )
        change.edit("/instances/" + seat + "/enable")
    original = admin.request(POLICY)
    require(original["writable"] and original["defaultCount"] == 32, "Managed shared pool unavailable")
    # The shared inventory is not a per-model reservation. Cover all pilot replicas with existing policy.
    admin.request(
        POLICY,
        dict(
            revision=original["policy"]["revision"],
            enabled=True,
            sharedCount=stock,
            targets=[dict(enabled=True, target={"apiProvider": ["film"]}, count=accounts + 1)]
            + (
                [dict(enabled=True, target={"apiProvider": ["text"]}, count=32 - stock)] if stock < 32 else []
            ),
        ),
        method="PUT",
    )


def measure(args, sdk, run, admin, alice, key, origin, submit, model):
    count = args.scale
    mode = args.scale_mode
    paid = mode == "paid"
    if mode != "observe":
        # Private disposable PG accounts only. Keep Messages at zero multiplier in both cases.
        admin.request("/api/v1/credits/accounts/alice/adjustments",
                      dict(requestId=str(uuid4()), kind="topup", amountPoints="5000",
                           reason="isolated mixed comparison", reference="mixed"))
    def check_points(complete):
        if mode == "observe":
            return
        balance = admin.request("/api/v1/credits/accounts/alice")
        meter = alice.request(BASE + "/keys")[0]["spend"]
        # 5 seconds, 24 fps, 864 x 496, one boundary frame, rounded up.
        hold = Decimal(50639 * 37 * count) / 1000000 if paid and not complete else Decimal(0)
        debit = Decimal(821 * 37 * count) / 1000000 if paid and complete else Decimal(0)
        require(Decimal(balance["heldPoints"]) == Decimal(meter["reservedPoints"]) == hold and
                Decimal(meter["totalPoints"]) == debit and Decimal(balance["settledPoints"]) == 5000 - debit and
                Decimal(balance["availablePoints"]) == 5000 - debit - hold, "Mixed wallet and Key evidence")
    elapsed = []
    delays = []
    stop = threading.Event()
    submitted = []
    start = time.monotonic()

    def chat():
        with client(run.url, key["token"]) as api:
            while not stop.is_set() or len(elapsed) < 5:
                before = time.monotonic()
                reply = api.messages.create(
                    model=CHAT, max_tokens=8, messages=[dict(role="user", content="hello")]
                )
                require(reply.content[0].text == "OK", "Wrong mixed chat response")
                elapsed.append(time.monotonic() - before)
                stop.wait(0.25)

    rejected = []

    def one(n):
        before = time.monotonic()
        try:
            task = submit(sdk, model)
        except Exception as err:
            rejected.append((n, getattr(err, "status_code", None), round(time.monotonic() - before, 3)))
        else:
            delays.append(time.monotonic() - before)
            submitted.append(task)

    with ThreadPoolExecutor(max_workers=args.submitters + 1) as pool:
        messages = pool.submit(chat)
        try:
            # Keep the existing ingress budget. Each accepted task reaches an actual HTTPS handler.
            futures = []
            for n in range(count):
                deadline = start + n / args.rate
                time.sleep(max(0, deadline - time.monotonic()))
                futures.append(pool.submit(one, n))
                if messages.done():
                    messages.result()
                if len(rejected) >= 5:
                    break
            for f in futures:
                f.result()
            print(
                "Accepted",
                len(submitted),
                "of",
                count,
                "video tasks in",
                round(time.monotonic() - start, 2),
                "seconds",
                flush=True,
            )
            if rejected:
                print(
                    "Rejected",
                    rejected[:5],
                    "upstream",
                    len(origin.creates),
                    "chats",
                    len(origin.chats),
                    "batches",
                    len(origin.batches),
                    "supply",
                    admin.request(POLICY)["coverage"],
                    flush=True,
                )
                if messages.done():
                    messages.result()
            require(
                len(set(submitted)) == count and len(origin.creates) == count, "Lost or duplicated create"
            )
            # Repeated status reads have no direct path to an upstream worker.
            for _ in range(10):
                sdk.get(task_id=submitted[0])
            require(not origin.singles, "Unexpected unbatched lookup")
            original = admin.request(SUPPLY)["providers"]
            require(original["messages"]["installedWorkers"] == 100, "Chat replica mismatch")
            require(
                sum(s["installedWorkers"] for s in original.values() if s.get("video")) == args.accounts + 1,
                "Video replica mismatch",
            )
            check_points(False)
            finish = time.monotonic()
            origin.hold.set()

            def complete():
                if messages.done():
                    messages.result()
                value = run.postgres.sql(
                    """
                    SELECT count(*),coalesce(sum(completion_tokens),0)
                    FROM llm.video_tasks WHERE state='succeeded'
                """
                ).strip()
                if value == f"{count}|{count*821}":
                    return True
                time.sleep(0.5)
                return False

            run.wait_for(complete, 150, "mixed supply convergence")
        finally:
            stop.set()
        messages.result()
    check_points(True)
    require(run.postgres.sql("SELECT count(*) FROM llm.video_receipts").strip() == str(count),
            "Missing final disposition")
    largest = max(len(ids) for _, ids in origin.batches)
    require(largest <= 20 and not origin.bad_route and not origin.singles, "Misrouted or oversized lookup")
    require(all(len(ids) == len(set(ids)) for _, ids in origin.batches), "Duplicate item in a batch")
    require(
        run.postgres.sql("SELECT count(distinct instance) FROM llm.video_tasks").strip()
        == str(args.accounts),
        "Not all video accounts participated",
    )
    require(len(origin.chats) == len(elapsed), "Wrong chat execution count")
    require(alice.request(BASE + "/usage/videos")["total"] == count, "Missing videos")

    def p95(durations):
        return round(1000 * sorted(durations)[math.ceil(len(durations) * 0.95) - 1], 2)

    print(
        "Mixed proof",
        json.dumps(
            dict(
                mode=mode,
                videos=count,
                videoInstances=args.accounts,
                chatWorkers=100,
                chatSuccess=len(elapsed),
                chatP95Ms=p95(elapsed),
                createP95Ms=p95(delays),
                completionSeconds=round(time.monotonic() - finish, 2),
                batches=len(origin.batches),
                singleReads=len(origin.singles),
                batchSizes=dict(Counter(len(ids) for _, ids in origin.batches)),
                singleReadEquivalent=sum(len(ids) for _, ids in origin.batches),
                # PostgreSQL publishes relation stats asynchronously. This sample can lag verified facts.
                observedTableUpdates=int(
                    run.postgres.sql(
                        "SELECT coalesce(sum(n_tup_upd),0) FROM pg_stat_all_tables WHERE schemaname='llm' AND relname='video_tasks'"
                    ).strip()
                ),
            ),
            sort_keys=True,
        ),
        flush=True,
    )
