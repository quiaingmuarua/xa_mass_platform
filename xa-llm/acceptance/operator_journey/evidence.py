"""Only controlled verdicts, identifiers and aggregates may leave the lab."""

import hashlib
import json
import time
import traceback
from contextlib import contextmanager
from pathlib import Path

from archives import require

STAGES = {
    "deployment": "标准 ZIP 部署与管理员登录",
    "supply": "首个渠道与账号",
    "authorization": "项目代理授权与客户原端激活",
    "playground": "消费者登录、签发 Key 与首单",
    "consumer": "SDK 消费与权限隔离",
    "operator": "供给扩张、模型授权与凭据轮换",
    "quota": "额度收缩与自然恢复",
    "fault": "上游故障与恢复",
    "recovery": "原目录重启与继续消费",
    "retirement": "撤权、停用与恢复",
    "reconciliation": "三方对账与环境清理",
}


def fingerprint(value):
    return hashlib.sha256(value.encode()).hexdigest()[:16]


def require_browser(writes, grants):
    require(writes == 0 and grants == 2, "First grants must come from the browser")


def verify_recovery(before, after, writes):
    require(before == after and writes == 0, "Unexpected bootstrap or persistence drift")


def verify_denial(status, expected, mid, before, after):
    require(status == expected and not mid and before == after, "Denied request was submitted or forwarded")


class Report:
    def __init__(self, output):
        self.out = output
        self.out.mkdir(parents=True, exist_ok=True)
        require(not any(self.out.iterdir()), "Output must be empty")
        self.stages = {k: dict(status="NOT_RUN") for k in STAGES}
        self.data = {"redis": {}, "passed": False}
        self.calls = []
        self.started = time.monotonic()
        self.step = "deployment"

    @contextmanager
    def stage(self, name):
        self.step = name
        row = self.stages[name]
        require(row["status"] == "NOT_RUN", "Repeated stage")
        print("Start", name, flush=True)
        start = time.monotonic()
        try:
            yield
        except BaseException:
            row["status"] = "FAILED"
            raise
        else:
            row["status"] = "PASSED"
        finally:
            row["seconds"] = round(time.monotonic() - start, 2)

    def finish(self, error=None):
        if error is not None:
            failed = self.step
            if self.stages[failed]["status"] == "PASSED":
                failed = "reconciliation"
            self.stages[failed]["status"] = "FAILED"
            for k, row in self.stages.items():
                if row["status"] == "NOT_RUN":
                    row.update(status="BLOCKED", by=failed)
            # Never serialize third-party exceptions, locators, headers or response bodies.
            sites = [
                f"{Path(f.filename).name}:{f.lineno}"
                for f in traceback.extract_tb(error.__traceback__)
                if "operator_journey" in f.filename or "acceptance" in f.filename
            ]
            category = {
                "deployment": "Deployment",
                "supply": "Supply",
                "authorization": "Authorization",
                "consumer": "Consumer",
                "playground": "Consumer",
                "recovery": "Recovery",
                "quota": "Quota",
                "operator": "Operator",
                "fault": "Supply",
                "retirement": "Authorization",
                "reconciliation": "Reconciliation",
            }[failed]
            if isinstance(error, (OSError, ImportError)):
                category = "Infrastructure"
            self.data["failure"] = dict(
                stage=failed, category=category, kind=type(error).__name__, sites=sites[-5:]
            )
            if isinstance(getattr(error, "status", None), int):
                self.data["failure"]["http"] = error.status
            print("Failed", self.data["failure"], flush=True)
        self.data["stage"] = self.data.get("failure", {}).get("stage", self.step)
        self.data["seconds"] = round(time.monotonic() - self.started, 2)
        self.data["passed"] = error is None and all(r["status"] == "PASSED" for r in self.stages.values())
        for name, value in [("summary", self.data), ("stages", self.stages), ("reconciliation", self.calls)]:
            (self.out / (name + ".json")).write_text(
                json.dumps(value, indent=2, ensure_ascii=False) + "\n", encoding="utf-8"
            )
        meta = self.data.get("runtime", {})
        lines = [
            "## XA LLM · Operator Journey",
            "",
            f"Runtime {meta.get('version','—')} · `{meta.get('gitCommit','—')}`",
            "",
            "|阶段|结果|秒|",
            "|---|---|---:|",
        ]
        for name, row in self.stages.items():
            lines.append(f"|{STAGES[name]}|{row['status']}|{row.get('seconds','—')}|")
        for label, section in (
            ("供应商", "supplier"),
            ("运营者", "operator"),
            ("消费者", "consumer"),
            ("操作成本", "effort"),
            ("失败位置", "failure"),
        ):
            if section in self.data:
                lines += ["", "### " + label, "", *[f"- {k} · {v}" for k, v in self.data[section].items()]]
        (self.out / "summary.md").write_text("\n".join(lines) + "\n", encoding="utf-8")
        return self.data["passed"]


COST = {"fake-flash": 1, "fake-pro": 3, "fake-reasoning": 5}


def verify_success(row, personal, event, *, mid, native, user, key, model, channel, account, worker):
    upstream = model.replace("lab-", "fake-")
    for view in (row, personal):
        require(
            view["messageId"] == mid and view["userId"] == user and view["consumptionKeyId"] == key,
            "Wrong caller",
        )
        require(
            view["requestedModel"] == model == view["model"]
            and view["requestedApiProvider"] == channel == view["actualApiProvider"],
            "Wrong model or route",
        )
        require(
            view["outcome"] == "completed"
            and view["submitted"]
            and view["upstreamStatus"] == view["gatewayStatus"] == 200
            and view["receiptVerified"]
            and view["terminalWritten"]
            and not view["writeFailed"],
            "Unverified delivery",
        )
    require(
        event["id"] == native
        and event["account"] == account
        and event["result"] == "completed"
        and event["model"] == row["upstreamRequestModel"] == upstream
        and event["charged"] == COST[upstream],
        "Unexpected execution or charge",
    )
    require(row.get("workerId") == worker and worker, "Wrong delivery Worker")
    require(not any(personal.get(k) for k in ("provider", "apiProvider", "workerId", "taskId", "preferredProvider")),
            "Private supply exposed")


def reconcile(calls, state):
    recent = state["recent"]
    stats = state["stats"]
    require(len(calls) == len(recent) <= 150 and not stats["active"], "Unmatched or excessive supplier calls")
    ids = {fingerprint(r["id"]) for r in recent}
    require(len(ids) == len(calls) and ids == {c["upstream"] for c in calls}, "Missing or duplicate execution")
    mids = [c["message"] for c in calls if "message" in c]
    require(len(mids) == len(set(mids)), "Repeated Runtime message")
    by_id = {fingerprint(r["id"]): r for r in recent}
    for c in calls:
        event = by_id[c["upstream"]]
        require(
            c["charged"] == event["charged"] and c["account"] == event["account"],
            "Mismatched per-call account or debit",
        )
        if c["result"] == "completed":
            require(c["receipt"] and c["terminal"], "Missing receipt")
    require(
        sum(c["charged"] for c in calls) == stats["charged"]
        and sum(c["charged"] > 0 for c in calls) == stats["executed"],
        "Unmatched debits",
    )
    return dict(received=len(calls), executed=stats["executed"], charged=stats["charged"], unexpectedDebits=0)
