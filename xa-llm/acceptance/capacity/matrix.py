"""A case has one immutable supply, one window and one or more independent client groups."""

from .world import A, B, C
from .provider import CONFIG

D = CONFIG["defaults"]


def closed(clients, profile, group="normal", model=A, **options):
    return dict(clients=clients, profile=profile, group=group, model=model, **options)


def paced(rate, group="normal", model=A):
    return dict(rate=rate, group=group, model=model, profile="short")


def plan():
    cases = []

    def add(name, size, loads, *, seconds=D["measure"], repetitions=3, warmup=30, **extra):
        cases.append(
            dict(
                name=name, size=size, loads=loads, seconds=seconds, repetitions=repetitions, warmup=warmup, **extra
            )
        )

    for p, n in [("short", 80), ("high", 24), ("large", 24)]:
        add("direct-" + p, 8, [closed(n, p)], direct=True, seconds=20, repetitions=1, warmup=5)
    add("default-ingress", 16, [paced(48)], default=True, repetitions=1)
    add("capacity-ingress", 16, [paced(48)], repetitions=1)
    for n in [8, 16, 32, 64]:
        for p in ["short", "standard"]:
            add(f"{p}-{n}", n, [closed(n, p)])
        if n != 16:
            for percent in [50, 85, 120]:
                add(f"arrival-{n}-{percent}", n, [], percent=percent)
    for kb, p in [(4, "context4"), (32, "standard"), (128, "context128"), (240, "large")]:
        add(f"context-{kb}", 32, [closed(24, p)])
    for p in ["low", "medium", "high"]:
        add("streaming-" + p + "-frequency", 32, [closed(24, p)])
    for length in [2, 10, 30]:
        for hz in [1, 20]:
            add(f"hold-{length}-{hz}", 32, [closed(24, f"hold{length}-{hz}")], seconds=D["longMeasure"])
    for n in [0, 8, 14]:
        add(
            f"shared-{n}",
            16,
            [paced(4, "A", A), paced(2, "C", C), closed(n, "long", "B", B)],
            mixed=True,
            seconds=D["longMeasure"],
        )
    for mode in ("reference", "slow", "stall", "cancel", "overload", "recovered"):
        loads = [closed(12, "standard")]
        if mode in ("slow", "stall", "cancel"):
            # Bounded waves. Cancelling continuously would change offered rate with latency.
            for offset in (32, 50, 68):
                loads.append(closed(4, "pressure", "disturbance", mode=mode, once=True, offset=offset))
        elif mode == "overload":
            loads.append(closed(24, "standard", "disturbance", offset=32))
        add(mode, 16, loads, recovery=mode not in ("reference", "recovered"))
    add("soak", 32, [closed(24, "mix")], repetitions=1, seconds=D["soak"])
    return cases


def select(suite, name):
    if name:
        by_name = {c["name"]: c for c in plan()}
        if name not in by_name:
            raise ValueError("Unknown capacity case")
        case = by_name[name]
        return ([by_name["short-" + str(case["size"])]] if "percent" in case else []) + [case]
    if suite == "baseline":
        return plan()
    return [
        dict(
            name="direct-smoke",
            size=8,
            loads=[closed(16, "short")],
            direct=True,
            warmup=2,
            seconds=5,
            repetitions=1,
        ),
        dict(
            name="smoke",
            size=8,
            loads=[closed(4, "short"), closed(2, "standard"), closed(1, "agent"), closed(1, "large")],
            warmup=3,
            seconds=7,
            repetitions=1,
        ),
        dict(
            name="smoke-competition",
            size=16,
            mixed=True,
            loads=[paced(4, "A", A), paced(2, "C", C), closed(8, "standard", "B", B)],
            warmup=3,
            seconds=6,
            repetitions=1,
        ),
    ]


def topology(case):
    if case.get("mixed"):
        return {"left": (12, [A, B]), "right": (4, [B, C])}
    return {"primary": (case["size"], [A])}
