"""Synthetic Ark tasks. Progress follows the simulator clock and never starts a per-task timer."""

from dataclasses import dataclass
import secrets
from threading import Lock
import time
from urllib.parse import parse_qs

from . import Problem

PATH = "/api/v3/contents/generations/tasks"
NEW_API = "/v1/video/generations"
FAST = "doubao-seedance-2-0-fast-260128"
MODELS = (
    "fake-seedance",
    FAST,
    "doubao-seedance-2-0-260128",
    "doubao-seedance-2-5-260628",
    "doubao-seedance-2-0-mini-260615",
)
TERMINAL = {"succeeded", "failed", "expired", "cancelled"}
LIMIT = 4096


@dataclass
class Task:
    id: str
    account: str
    model: str
    began: float
    created: int
    options: dict
    status: str = "queued"
    updated: int = 0

    def advance(self, now, mode):
        if self.status in TERMINAL:
            return
        age = now - self.began
        if mode == "queued" or (mode == "normal" and age < 2):
            return
        status = mode if mode != "normal" else ("running" if age < 6 else "succeeded")
        if status != self.status:
            self.status = status
            self.updated = self.created + int(age)

    def view(self, origin):
        row = dict(
            id=self.id,
            model=self.model,
            created_at=self.created,
            updated_at=self.updated or self.created,
            status=self.status,
            **self.options
        )
        if self.status == "succeeded":
            row.update(
                usage=dict(completion_tokens=821, total_tokens=884),
                content=dict(video_url=origin + "/demo.mp4"),
            )
        elif self.status == "failed":
            row["error"] = dict(code="SyntheticFailure", message="Simulated generation failure")
        return row


class Videos:
    def __init__(self, clock=time.monotonic, epoch=time.time):
        self.clock = clock
        self.epoch = epoch
        self.lock = Lock()
        self.tasks = {}
        self.modes = {}

    def configure(self, account, mode):
        if mode not in ("normal", "queued", "running", "succeeded", "failed", "expired"):
            raise Problem(400, "invalid_video_mode")
        with self.lock:
            self.modes[account] = mode

    def observe(self):
        with self.lock:
            now = self.clock()
            recent = []
            for task in reversed(self.tasks.values()):
                task.advance(now, self.modes.get(task.account, "normal"))
                recent.append(dict(id=task.id, account=task.account, model=task.model, status=task.status))
                if len(recent) == 20:
                    break
            return dict(recent=recent, modes=dict(self.modes), count=len(self.tasks))

    def new_api(self, account, method, path, data, origin):
        # Same clock, task storage and account isolation. Only metadata controls the actual tier.
        if method == "POST" and path == NEW_API:
            if not isinstance(data, dict) or data.get("model") != FAST or not isinstance(data.get("prompt"), str):
                raise Problem(400, "invalid_video")
            meta = data.get("metadata", {})
            if not isinstance(meta, dict):
                raise Problem(400, "invalid_video")
            spec = dict(resolution="720p", duration=4, generate_audio=True,
                        content=[dict(type="text", text=data["prompt"])])
            spec.update(meta)
            spec["model"] = FAST
            ack = self.request(account, "POST", PATH, spec, origin)
            return dict(id=ack["id"], task_id=ack["id"], status="queued")
        if method != "GET" or not path.startswith(NEW_API + "/"):
            raise Problem(404, "not_found")
        item = self.request(account, "GET", PATH + path[len(NEW_API):], None, origin)
        state = {"queued": "SUBMITTED", "running": "IN_PROGRESS", "succeeded": "SUCCESS",
                 "failed": "FAILURE"}.get(item["status"], item["status"].upper())
        task_id = item.pop("id")
        row = dict(id=7, task_id=task_id, status=state, created_at=item["created_at"],
                   updated_at=item["updated_at"], data=dict(item, id="upstream-private"))
        if state == "SUCCESS":
            row["result_url"] = item["content"]["video_url"]
        elif state == "IN_PROGRESS":
            row["completed_at"] = item["updated_at"]
        return dict(code="success", data=row)

    def request(self, account, method, path, data, origin):
        base, _, query = path.partition("?")
        if base == NEW_API or base.startswith(NEW_API + "/"):
            return self.new_api(account, method, path, data, origin)
        with self.lock:
            now = self.clock()
            mode = self.modes.get(account, "normal")
            if base == PATH and method == "POST" and not query:
                if (
                    data.get("model") not in MODELS
                    or not isinstance(data.get("content"), list)
                    or not data["content"]
                ):
                    raise Problem(400, "invalid_video")
                if data.get("callback_url") or data.get("draft"):
                    raise Problem(400, "unsupported_video_option")
                if len(self.tasks) >= LIMIT:
                    for old in self.tasks.values():
                        old.advance(now, self.modes.get(old.account, "normal"))
                        if old.status in TERMINAL:
                            del self.tasks[old.id]
                            break
                    else:
                        raise Problem(429, "video_capacity")
                key = "cgt-" + secrets.token_hex(16)
                options = dict(duration=5, ratio="16:9", resolution="480p", service_tier="default")
                if data.get("resolution") in ("480p", "720p", "1080p"):
                    options["resolution"] = data["resolution"]
                if data.get("ratio") in ("16:9", "9:16", "1:1", "4:3", "3:4", "21:9", "adaptive"):
                    options["ratio"] = data["ratio"]
                for field in ("duration", "frames", "seed"):
                    if type(data.get(field)) is int:
                        options[field] = data[field]
                if type(data.get("generate_audio")) is bool:
                    options["generate_audio"] = data["generate_audio"]
                if data.get("service_tier") in ("default", "flex"):
                    options["service_tier"] = data["service_tier"]
                # Raw prompts, media, incoming headers, safety IDs and callbacks are never retained.
                self.tasks[key] = Task(key, account, data["model"], now, int(self.epoch()), options)
                return {"id": key}
            if base == PATH and method == "GET":
                return self._list(account, query, origin, now, mode)
            if not base.startswith(PATH + "/") or query:
                raise Problem(404, "video_not_found")
            key = base[len(PATH) + 1 :]
            task = self.tasks.get(key)
            if task is None or task.account != account:
                raise Problem(404, "video_not_found")
            task.advance(now, mode)
            if method == "GET":
                return task.view(origin)
            if method == "DELETE":
                if task.status == "running":
                    raise Problem(400, "running")
                if task.status == "queued":
                    task.advance(now, "cancelled")
                else:
                    del self.tasks[key]
                return {}
            raise Problem(404, "not_found")

    def _list(self, account, query, origin, now, mode):
        try:
            params = parse_qs(query, keep_blank_values=True, max_num_fields=510)
            if params.keys() - {
                "page_size",
                "page_num",
                "filter.task_ids",
                "filter.model",
                "filter.status",
                "filter.service_tier",
            }:
                raise ValueError
            page = int(params.get("page_num", ["1"])[0])
            size = int(params.get("page_size", ["10"])[0])
            ids = set(params.get("filter.task_ids", []))
            if page < 1 or not 1 <= size <= 500 or len(ids) > 500:
                raise ValueError
        except ValueError:
            raise Problem(400, "invalid_video_query") from None
        matches = []
        candidates = (self.tasks.get(i) for i in sorted(ids)) if ids else reversed(self.tasks.values())
        for task in candidates:
            if task is None or task.account != account:
                continue
            task.advance(now, mode)
            item = task.view(origin)
            if all(
                item.get(k[7:]) in values
                for k, values in params.items()
                if k.startswith("filter.") and k != "filter.task_ids"
            ):
                matches.append(item)
        return dict(total=len(matches), items=matches[(page - 1) * size : page * size])
