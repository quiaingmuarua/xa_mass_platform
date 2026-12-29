"""The entire simulation is in memory. All transitions are short and contain no I/O."""

from collections import Counter, deque
from dataclasses import dataclass, field
from datetime import datetime, timedelta, timezone
from threading import Lock
from time import monotonic_ns
from uuid import uuid4

from . import Problem
from .video import Videos


@dataclass(frozen=True)
class Model:
    cost: int
    firstMs: int
    intervalMs: int
    chunks: int


MODELS = {
    "fake-flash": Model(1, 100, 30, 12),
    "fake-pro": Model(3, 500, 60, 24),
    "fake-reasoning": Model(5, 2000, 100, 32),
}
PERIODS = {"5h": 5, "1d": 24, "7d": 168}
HOUR = 3_600_000_000
PRE = {"unauthorized": 401, "rate_limit": 429, "before_error": 503}
STREAM_ONLY = {"stream_error", "stream_drop", "missing_final_usage"}
FAULTS = set(PRE) | STREAM_ONLY | {"normal", "after_error", "disconnect", "timeout", "cache_read"}
MAX_ACTIVE = 64
MAX_RECENT = 500
MAX_ADVANCE = 24 * 365 * 100


def integer(value, low, high):
    if type(value) is not int or not low <= value <= high:
        raise Problem(400, "invalid_value")
    return value


def iso(t):
    return t.isoformat().replace("+00:00", "Z")


@dataclass
class Window:
    limit: int
    used: int = 0
    period: int = 0

    def refresh(self, name, elapsed):
        index = elapsed // (PERIODS[name] * HOUR)
        if index != self.period:
            self.period, self.used = index, 0

    def usage(self, name, elapsed, utc):
        width = PERIODS[name] * HOUR
        reset = utc + timedelta(microseconds=width - elapsed % width)
        return dict(
            window=name,
            limit=self.limit,
            used=self.used,
            remaining=self.limit - self.used,
            reset_at=iso(reset),
            window_start=iso(reset - timedelta(microseconds=width)),
        )


@dataclass
class Account:
    name: str
    windows: dict = field(default_factory=dict)
    balance: int | None = None
    models: tuple = tuple(MODELS)
    timing: dict = field(default_factory=dict)
    fault: str = "normal"
    once: bool = True
    tool: bool = False
    stats: Counter = field(default_factory=Counter)
    adjustments: int = 0

    def refresh(self, elapsed):
        for name, window in self.windows.items():
            window.refresh(name, elapsed)

    def usage(self, elapsed, utc):
        self.refresh(elapsed)
        data = dict(observedAt=iso(utc), mode="unlimited")
        if self.windows:
            data.update(
                mode="quota_limited",
                rate_limits=[w.usage(name, elapsed, utc) for name, w in self.windows.items()],
            )
        if self.balance is not None:
            data.update(mode="balance", balance=self.balance, remaining=self.balance, reference=100)
        return data

    def charge(self, amount, stream):
        fault = self.fault if stream or self.fault not in STREAM_ONLY else "normal"
        if fault in PRE:
            if self.once:
                self.fault = "normal"
            raise Problem(PRE[fault], fault)
        if any(w.limit - w.used < amount for w in self.windows.values()) or (
            self.balance is not None and self.balance < amount
        ):
            raise Problem(429, "exhausted")
        if self.once and fault != "normal":
            self.fault = "normal"
        for w in self.windows.values():
            w.used += amount
        if self.balance is not None:
            self.balance -= amount
        return fault


def presets():
    def plan(name, short, week, used=0):
        return Account(name, {"5h": Window(short, used), "7d": Window(week)})

    return {
        "unlimited": Account("Unlimited"),
        "pro-a": plan("Pro A", 100, 500),
        "pro-b": plan("Pro B", 100, 500),
        "max": plan("Max", 500, 3000),
        "balance": Account("Balance", balance=100),
        "free": Account("Free", {"1d": Window(20)}, models=("fake-flash",)),
        "exhausted": plan("Exhausted", 100, 500, 100),
        "invalid": Account("Invalid", models=()),
    }


@dataclass
class Call:
    started: int = field(default_factory=monotonic_ns)
    id: str = field(default_factory=lambda: "msg_" + uuid4().hex)
    account: str | None = None
    model: str | None = None
    stream: bool | None = None
    input: int = 0
    output: int = 0
    charge: int = 0
    fault: str = "normal"
    tool: bool = False
    first_ms: float | None = None
    result: str = "interrupted"

    def ms(self):
        return round((monotonic_ns() - self.started) / 1e6, 2)


class Simulation:
    def __init__(self, clock=monotonic_ns, utc=lambda: datetime.now(timezone.utc)):
        self.lock = Lock()
        self.clock, self.utc = clock, utc
        self._reset()

    def _reset(self):
        self.start, self.epoch, self.hours = self.clock(), self.utc(), 0
        self.videos = Videos(
            lambda: self._now()[0] / 1_000_000, lambda: self.epoch.timestamp() + self._now()[0] / 1_000_000
        )
        self.accounts = presets()
        self.usage_reads = 0
        self.stats = Counter()
        self.per_model = {m: Counter() for m in MODELS}
        self.recent = deque(maxlen=MAX_RECENT)

    def _now(self):
        elapsed = (self.clock() - self.start) // 1000 + self.hours * HOUR
        return elapsed, self.utc()

    def usage(self, name):
        with self.lock:
            self.usage_reads += 1
            return self.accounts[name].usage(*self._now())

    def state(self):
        with self.lock:
            elapsed, utc = self._now()
            accounts = [
                dict(
                    id=name,
                    name=a.name,
                    models=a.models,
                    quota=a.usage(elapsed, utc),
                    fault=a.fault,
                    once=a.once,
                    tool=a.tool,
                    timing=a.timing,
                    stats=dict(a.stats),
                    adjustments=a.adjustments,
                )
                for name, a in self.accounts.items()
            ]
            return dict(
                real=iso(utc),
                virtual=iso(self.epoch + timedelta(microseconds=elapsed)),
                hours=self.hours,
                accounts=accounts,
                stats=dict(self.stats),
                models={m: dict(vars(defaults), stats=dict(self.per_model[m])) for m, defaults in MODELS.items()},
                usageReads=self.usage_reads,
                recent=list(self.recent),
                videos=self.videos.observe(),
                capacity=MAX_ACTIVE,
                retention=MAX_RECENT,
            )

    def admit(self, call):
        with self.lock:
            account = self.accounts[call.account]
            if call.model not in account.models:
                raise Problem(403, "model_denied")
            if self.stats["active"] >= MAX_ACTIVE:
                raise Problem(503, "busy")
            account.refresh(self._now()[0])
            model = MODELS[call.model]
            call.fault = account.charge(model.cost, call.stream)
            call.charge = model.cost
            call.tool = account.tool
            for stats in self._counters(call):
                stats["executed"] += 1
                stats["charged"] += call.charge
                stats["active"] += 1
                stats["peak"] = max(stats["peak"], stats["active"])
            return Model(**{**vars(model), **account.timing})

    def _counters(self, call):
        yield self.stats
        if call.account in self.accounts:
            yield self.accounts[call.account].stats
        if call.model in self.per_model:
            yield self.per_model[call.model]

    def finish(self, call):
        with self.lock:
            elapsed, now = self._now()
            for stats in self._counters(call):
                if call.charge:
                    stats["active"] -= 1
                else:
                    stats["rejected"] += 1
                stats["finished"] += 1
                stats[call.result] += 1
            self.recent.appendleft(
                dict(
                    id=call.id,
                    account=call.account,
                    model=call.model,
                    stream=call.stream,
                    input=call.input,
                    output=call.output,
                    charged=call.charge,
                    firstMs=call.first_ms,
                    durationMs=call.ms(),
                    result=call.result,
                    time=iso(now),
                    virtual=iso(self.epoch + timedelta(microseconds=elapsed)),
                )
            )

    def control(self, action, body):
        with self.lock:
            if action == "reset" and not body:
                if self.stats["active"]:
                    raise Problem(409, "active_executions")
                self._reset()
                return
            if action == "advance" and set(body) == {"hours"}:
                self.hours += integer(body["hours"], 1, MAX_ADVANCE - self.hours)
                return
            name = body.get("account")
            if not isinstance(name, str) or name not in self.accounts or name == "invalid":
                raise Problem(400, "invalid_account")
            a = self.accounts[name]
            a.refresh(self._now()[0])
            fields = body.keys() - {"account"}
            if action == "video" and fields == {"mode"}:
                self.videos.configure(name, body["mode"])
                return
            if action == "window" and fields == {"window", "remaining"}:
                key = body["window"]
                if not isinstance(key, str) or key not in a.windows:
                    raise Problem(400, "invalid_window")
                w = a.windows[key]
                w.used = w.limit - integer(body["remaining"], 0, w.limit)
            elif action in ("balance", "recharge") and a.balance is not None and fields == {"amount"}:
                amount = integer(body["amount"], 0, 10**9)
                a.balance = integer(amount + (a.balance if action == "recharge" else 0), 0, 10**9)
            elif action == "restore" and not fields:
                for w in a.windows.values():
                    w.used = 0
                if a.balance is not None:
                    a.balance = 100
            elif action == "defaults" and not fields:
                initial = presets()[name]
                for key, window in a.windows.items():
                    window.used = initial.windows[key].used
                a.balance = initial.balance
                a.timing, a.fault, a.once, a.tool = {}, "normal", True, False
            elif action == "behavior" and fields <= {"firstMs", "intervalMs", "chunks", "fault", "once", "tool"}:
                fault, once, tool = body.get("fault", a.fault), body.get("once", a.once), body.get("tool", a.tool)
                if (
                    not isinstance(fault, str)
                    or fault not in FAULTS
                    or type(once) is not bool
                    or type(tool) is not bool
                ):
                    raise Problem(400, "invalid_behavior")
                timing = dict(a.timing)
                for field_name, low, high in (
                    ("firstMs", 0, 120000),
                    ("intervalMs", 0, 120000),
                    ("chunks", 1, 256),
                ):
                    if field_name in body:
                        value = body[field_name]
                        if value is None:
                            timing.pop(field_name, None)
                        else:
                            timing[field_name] = integer(value, low, high)
                a.timing, a.fault, a.once, a.tool = timing, fault, once, tool
            else:
                raise Problem(400, "invalid_operation")
            a.adjustments += 1
