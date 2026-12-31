"""Synthetic Ark tasks. Progress follows the simulator clock and never starts a per-task timer."""

from dataclasses import dataclass
import secrets
from threading import Lock
import time
from urllib.parse import parse_qs

from . import Problem

PATH = "/api/v3/contents/generations/tasks"
DOUBAO = "/doubao" + PATH
FAST = "doubao-seedance-2-0-fast-260128"
DRAFT_MODEL = "doubao-seedance-2-5-260628"
MODELS = (
    "fake-seedance",
    FAST,
    "doubao-seedance-2-0-260128",
    DRAFT_MODEL,
    "doubao-seedance-2-5-flash-261115",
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

    def request(self, account, method, path, data, origin):
        base, _, query = path.partition("?")
        # The /doubao mount accepts the native body and returns the same task shape, but has no list/delete.
        doubao = base == DOUBAO or base.startswith(DOUBAO + "/")
        if doubao:
            if method != ("POST" if base == DOUBAO else "GET"):
                raise Problem(405, "method_not_allowed")
            base = base.removeprefix("/doubao")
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
                if data.get("callback_url") is not None or any(
                    not isinstance(part, dict) or part.get("type") == "draft_task" for part in data["content"]
                ):
                    raise Problem(400, "unsupported_video_option")
                if data.get("draft") is not None and type(data["draft"]) is not bool:
                    raise Problem(400, "invalid_video")
                if data.get("draft") and (
                    not doubao or data["model"] != DRAFT_MODEL or data.get("resolution") != "480p"
                ):
                    raise Problem(400, "unsupported_video_option")
                if len(self.tasks) >= LIMIT:
                    for old in self.tasks.values():
                        old.advance(now, self.modes.get(old.account, "normal"))
                        if old.status in TERMINAL:
                            del self.tasks[old.id]
                            break
                    else:
                        raise Problem(429, "video_capacity")
                key = ("task_" if doubao else "cgt-") + secrets.token_hex(16)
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
                if doubao:
                    options["draft"] = data.get("draft") is True
                if data.get("return_last_frame") is True:
                    options["return_last_frame"] = True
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
            if task is None or task.account != account or key.startswith("task_") != doubao:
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
            if task is None or task.account != account or task.id.startswith("task_"):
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
