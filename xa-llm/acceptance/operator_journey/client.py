"""Small proof-only clients. No default user, transport retries or implicit approval."""

import json
import time
from urllib.parse import urlsplit

from archives import require

BASE = "/api/v1/llm"
SUPPLY = BASE + "/supply"
DEFS = SUPPLY + "/definitions"
GROUPS = BASE + "/consumption/groups"


class RequestFailure(Exception):
    def __init__(self, method, status):
        super().__init__(f"Management {method} HTTP {status}")
        self.status = status


class ManagementClient:
    def __init__(self, gate, key, *, requests_per_second=None):
        if not isinstance(key, str) or not key.strip():
            raise ValueError("An explicit credential is required")
        self._interval = 1 / requests_per_second if requests_per_second else 0
        self._next = 0
        self._gate = gate
        self._key = key
        self.writes = 0

    def request(self, path, body=None, *, expected=200, method=None):
        method = method or ("POST" if body is not None else "GET")
        check_path = urlsplit(path)
        if (
            not path.startswith("/api/v1/")
            or check_path.netloc
            or check_path.fragment
            or ".." in path
            or "%" in check_path.path
            or "\\" in path
            or "//" in path
            or method not in {"GET", "POST", "DELETE", "PUT"}
        ):
            raise ValueError("Invalid management operation")
        if method != "GET" and not path.endswith(("/observe", "/review")):
            self.writes += 1
        if self._interval:
            delay = self._next - time.monotonic()
            if delay > 0:
                time.sleep(delay)
            self._next = time.monotonic() + self._interval
        try:
            status, data, _ = self._gate.request(
                "localhost",
                method,
                path,
                self._key,
                headers={"Content-Type": "application/json"},
                body=None if body is None else json.dumps(body),
            )
            if status not in (expected if isinstance(expected, tuple) else (expected,)):
                raise RequestFailure(method, status)
            return json.loads(data) if data and status < 400 else None
        except RequestFailure:
            raise
        except Exception:
            raise RequestFailure(method, "unconfirmed") from None

    def member(self, user):
        return self.request(BASE + "/members", dict(userId=user, displayName=user.title()), expected=201)[
            "accessKey"
        ]

    def usage(self, mid, *, global_scope=False):
        return self.request(BASE + "/usage?messageId=" + mid + ("&scope=global" if global_scope else ""))[
            "recent"
        ]

    def cooldown(self, host, provider):
        return self.request(
            SUPPLY + "/cooldowns/observe", dict(hostKey=host, providerId=provider, builtIn=True)
        )

    def hold(self, host, provider, until):
        fresh = self.cooldown(host, provider)
        require(fresh["complete"] and fresh["matched"], "Missing instance")
        receipt = self.request(
            SUPPLY + "/cooldowns",
            dict(
                hostKey=host,
                providerId=provider,
                builtIn=True,
                selection=fresh["selection"],
                cooldownUntil=until,
            ),
        )
        require(receipt["complete"] and not receipt["unconfirmed"] and not receipt["failed"], "Incomplete hold")


class SupplyChanges:
    """Use the caller's own transport checks and preserve both management revisions."""

    def __init__(self, request):
        self.request = request

    def define(self, collection, name, **body):
        return self.request(
            DEFS + "/" + collection,
            dict(revision=self.request(DEFS)["revision"], operation="create", id=name, **body),
            expected=201,
        )

    def edit(self, path, *, draining=False, **body):
        expected = 201 if path in ("/channels/reference", "/instances") else (200, 202) if draining else 200
        return self.request(
            SUPPLY + path, dict(revision=self.request(SUPPLY)["revision"], **body), expected=expected
        )

    def review(self, **change):
        current = self.request(GROUPS)
        draft = dict(revision=current["revision"], definitionRevision=current["definitionRevision"], **change)
        return draft, self.request(GROUPS + "/review", draft)

    def apply(self, draft, review):
        require(bool(review.get("confirmation")), "Missing review confirmation")
        return self.request(GROUPS, dict(draft, confirmation=review["confirmation"]))
