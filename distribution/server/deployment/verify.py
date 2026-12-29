"""Platform and gateway checks with fixed, packaged application probes."""

import http.client
import json
import re

import batch_checks_upgrade
import xa_llm_probe
from verify_upgrade import request_page
from .config import LOGIN_PROVIDERS
from .common import Problem, need, pending, secret


def verify_login_providers(svc, *, existing=False):
    """Read the public workbench entry without credentials or calls to the external providers."""
    expected = sorted(svc.cfg.login_providers)
    state = "blocked" if existing else "pending_acceptance"
    try:
        status, body = svc.request("/api/v1/auth/providers")
        providers = json.loads(body) if status == 200 else None
    except (OSError, http.client.HTTPException, ValueError):
        providers = None
    if (not isinstance(providers, list) or any(name not in LOGIN_PROVIDERS for name in providers)
            or len(set(providers)) != len(providers)):
        raise Problem("LOGIN_PROVIDERS_UNAVAILABLE",
                      "Check the public login provider endpoint and console ingress, then rerun verification.",
                      expected=expected, status=state, retryable=True)
    if sorted(providers) != expected:
        raise Problem("LOGIN_PROVIDERS_MISMATCH",
                      "Compare authentication settings and Runtime credentials with the configured providers.",
                      expected=expected, actual=sorted(providers), status=state, retryable=True)


def check_installed(svc, receipt):
    """Live health only. An accepted deployment retains its own business evidence."""
    verify_login_providers(svc, existing=True)
    cfg = svc.cfg
    headers = {"Authorization": "Bearer " + secret(cfg.admin)}

    def get(route):
        status, body = svc.request("/api/v1" + route, headers=headers)
        need(status == 200, "HEALTH_UNAVAILABLE", "Check the accepted service at " + route, retryable=True)
        return json.loads(body)

    need("platform.manage" in get("/me")["role"]["permissions"], "ADMIN_ACCESS", "Check administrator access.")
    if cfg.apps.get("llm"):
        xa_llm_probe.health(get,receipt)


def entry_pages(svc):
    for route in ("/", "/llm/") if svc.cfg.apps["llm"] else ("/",):
        status, page, no_store = request_page(svc.request, route)
        if status != 200 or not no_store or "<html" not in page:
            pending("Check packaged HTML and Cache-Control at " + route)
        scripts = re.findall(r'<script\b[^>]*\bsrc=["\x27]([^"\x27]+)["\x27]', page)
        if not scripts or not all(
            re.fullmatch(r"/?(?:llm/)?(?:assets|static/js)/[a-zA-Z0-9_.-]+\.js", s) for s in scripts
        ):
            pending("Check the entry script in the installed HTML at " + route)
        for script in scripts:
            path = script if script.startswith("/") else route + script
            code, bundle = svc.request(path)
            if code != 200 or not bundle or "<html" in bundle[:80]:
                pending("Check packaged script delivery at " + path)


def verify(svc, activation, accepted=None, *, accept_calls=None, journey=None):
    cfg = svc.cfg
    key = secret(cfg.admin)
    headers = {"Authorization": "Bearer " + key}

    def read(route, observation=None):
        status, body = svc.request("/api/v1" + route, headers=headers, observation=observation)
        if status != 200:
            pending("Check the administrator and enabled application at " + route.split("?")[0])
        return json.loads(body)

    need(svc.request("/api/v1/me")[0] == 401, "AUTH_BOUNDARY", "Inspect the authentication boundary.")
    if "platform.manage" not in read("/me")["role"]["permissions"]:
        pending("Provide a valid administrator login.")
    entry_pages(svc)
    if cfg.apps["batch-checks"]:
        batch_checks_upgrade.verify(read,activation,accepted)
    if cfg.apps["messages"]:
        if not read("/messages/catalog").get("applications") or not read("/projects/messages"):
            pending("Check the configured Messages applications and Project.")
    if not cfg.apps["llm"]:
        return {"checks": cfg.apps}
    return xa_llm_probe.verify(svc, key, read, activation, accepted, accept_calls, journey)
