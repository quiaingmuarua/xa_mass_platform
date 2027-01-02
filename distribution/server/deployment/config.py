"""Validate deployment intent. Business rows never enter the configuration fingerprint."""

import json
from pathlib import Path
import re
from urllib.parse import urlsplit

from .common import ENV, absolute, canonical, checksum, digest, execute, need, private, read_json, secret


def section(obj, name, allowed, required=True):
    data = obj.get(name, None if required else {})
    need(
        isinstance(data, dict) and set(data) <= set(allowed.split()),
        "CONFIG_FIELDS",
        f"Check required section {name} and its allowed fields.",
    )
    return data


def text_dimensions(pool):
    """Upgrade an existing TARGET declaration without replacing operator dimensions."""
    dimensions = pool["dimensions"]
    for name, key in (("messagesModel", "chat.messages.models"), ("responsesModel", "chat.responses.models")):
        spec = {"name": name, "property-key": key, "source": "worker", "multi-value": True, "required": False}
        existing = [d for d in dimensions if d["name"] == name or d.get("property-key") == key]
        need(not existing or existing == [spec], "LLM_DIMENSION_CONFLICT", f"Check {name} in chat-model-target.")
        if not existing:
            dimensions.append(spec)
    need(
        len(dimensions) <= 6,
        "LLM_DIMENSION_LIMIT",
        "Review custom chat-model-target dimensions. With both native protocols at most six are supported.",
    )


def user_grants(host):
    users = section(host, "users", "role-permission-grants-json member-permission-grants-json")

    def unique(entries):
        value = dict(entries)
        need(len(entries) == len(value), "DUPLICATE_GRANT", "Declare each permission target once.")
        return value

    for field, raw in users.items():
        try:
            grants = json.loads(raw, object_pairs_hook=unique)
        except (TypeError, ValueError):
            grants = None
        need(isinstance(grants, dict), "MEMBER_GRANTS_FORMAT", f"Supply users.{field} as a JSON object string.")
        for target, permissions in grants.items():
            member = field == "member-permission-grants-json"
            if member:
                need(re.fullmatch("[1-9a-z][0-9a-z]{3,8}", target),
                     "MEMBER_TARGET", "Use an exact existing member ID.")
                allowed = {"runtime.view", "batch-checks.configuration", "batch-checks.diagnostics"}
            else:
                need(target == "admin", "ROLE_TARGET",
                     "Retain only admin in role-permission-grants-json. Remove operator from the target overlay "
                     "and repeat --dry-run for the required member IDs. Preserve the installed runtime.yaml.")
                allowed = {"chat.use", "runtime.view", "console.view", "messages.use", "batch-checks.tasks",
                           "batch-checks.configuration", "batch-checks.diagnostics"}
            need(isinstance(permissions, list) and (permissions or not member)
                 and all(isinstance(p, str) and p in allowed for p in permissions)
                 and len(set(permissions)) == len(permissions),
                 "INVALID_GRANTS", f"Check the unique allowed permissions in users.{field}.")


def flag(data, field, default=False):
    value = data.get(field, default)
    need(type(value) is bool, "CONFIG_TYPE", "Use true or false for " + field)
    return value


def name(value):
    need(
        isinstance(value, str) and re.fullmatch("[a-zA-Z0-9_-]{1,63}", value),
        "CONFIG_ID",
        "Use a simple deployment, account or service name.",
    )
    return value


def yaml(jar, path):
    need(path.is_file() and path.stat().st_size <= 2**20, "CONFIG_FILE", "Supply a YAML object up to 1 MiB.")
    result = execute(["java", "-jar", jar, "deployment-input"], data=path.read_bytes(), code="INVALID_YAML")
    return json.loads(result.stdout)


def combine(target, source):
    for key, value in source.items():
        if isinstance(value, dict) and isinstance(target.get(key), dict):
            combine(target[key], value)
        else:
            need(
                key not in target or target[key] == value,
                "CONFLICTING_OVERRIDE",
                "Remove duplicate owners for host or application configuration.",
            )
            target[key] = value


LIMITS = (
    "worker-processes worker-connections worker-rlimit-nofile worker-connection-limit "
    "worker-total-connection-limit worker-requests-per-second worker-request-burst "
    "admin-requests-per-second admin-request-burst admin-keepalive-requests http2-max-concurrent-streams"
)


def ingress_limits(ingress):
    values = section(ingress, "limits", LIMITS, False)
    need(
        all(type(v) is int and v > 0 for v in values.values()), "INGRESS_LIMITS", "Use positive integer limits."
    )
    return {k.replace("-", "_"): v for k, v in values.items()}


LOGIN_PROVIDERS = ("github", "google")


def configure_login(raw, mass, credentials):
    auth = section(raw, "authentication", "public-origin " + " ".join(LOGIN_PROVIDERS), False)
    enabled = []
    for provider in LOGIN_PROVIDERS:
        client = section(auth, provider, "enabled client-id client-secret-file", False)
        if not flag(client, "enabled"):
            continue
        need("ingress" in mass and auth.get("public-origin") == mass["ingress"]["portal-origin"],
             "LOGIN_ORIGIN", "Use the exact HTTPS console origin for authentication.")
        client_id = client.get("client-id")
        need(isinstance(client_id, str) and re.fullmatch(r"[A-Za-z0-9._-]{1,255}", client_id)
             and client.get("client-secret-file"), "LOGIN_CLIENT", "Supply the client id and private secret file.")
        path = absolute(client["client-secret-file"])
        need(private(path).stat().st_size <= 4096 and secret(path).strip(), "LOGIN_SECRET", "Check the login secret file.")
        enabled.append(provider)
        credentials["login-" + provider] = path
        mass.setdefault("authentication", {"public-origin": auth["public-origin"]})[provider] = {
            "enabled": True, "client-id": client_id
        }
    return enabled


class Config:
    def __init__(self, root, identity, path):
        self.root, self.identity = root, identity
        self.input_path = path
        self.jar = root / identity["jar"]
        parsed = yaml(self.jar, path)
        self.contract = parsed["runtimeContract"]
        raw = parsed["config"]
        section(
            {"config": raw},
            "config",
            "deployment runtime database redis ingress applications initialization acceptance authentication",
        )
        self.id = name(section(raw, "deployment", "id")["id"])
        rt = section(
            raw,
            "runtime",
            "profile service user install-root configuration-root http-port adapter-port "
            "host-config groups-file initial-heap-mib maximum-heap-mib memory-limit-mib open-files",
        )
        need(rt.get("profile", "consumer") == "consumer", "PROFILE", "Use the production consumer profile.")
        self.service = name(rt.get("service", "xa-mass"))
        need(
            not self.service.startswith("-") and self.service != "xa-mass-deploy",
            "SERVICE_NAME",
            "Choose a dedicated Runtime unit name.",
        )
        self.user = name(rt.get("user", "xa-mass"))
        import pwd
        need(pwd.getpwnam(self.user).pw_uid > 0, "RUNTIME_USER", "Provision a non-root Runtime account.")
        self.initial_heap = rt.get("initial-heap-mib")
        self.max_heap = rt.get("maximum-heap-mib")
        self.memory = rt.get("memory-limit-mib")
        self.nofile = rt.get("open-files", 65536)
        need(
            all(
                type(v) is int and v > 0
                for v in (self.initial_heap, self.max_heap, self.memory, self.nofile)
                if v is not None
            )
            and (not self.initial_heap or self.max_heap and self.initial_heap <= self.max_heap)
            and (not self.memory or self.max_heap and self.max_heap < self.memory),
            "RUNTIME_LIMITS",
            "Check positive heap, memory and file limits.",
        )
        self.home = absolute(rt.get("install-root", "/opt/xa-mass"))
        self.etc = absolute(rt.get("configuration-root", "/etc/xa-mass"))
        self.port, self.adapter = rt.get("http-port", 18182), rt.get("adapter-port", 18183)
        need(
            all(type(p) is int and 1024 <= p <= 65535 for p in (self.port, self.adapter))
            and self.port != self.adapter,
            "PORTS",
            "Use two distinct unprivileged ports.",
        )
        self.release = self.home / "releases" / identity["tag"]
        self.current = self.home / "current"
        self.runtime = self.etc / "runtime.yaml"
        self.state = self.etc / "deployment.json"
        self.op = self.etc / "deployment-operation.json"
        self.audit = self.etc / "operations.log"
        self.receipt = self.etc / "release.json"
        self.bootstrap = section(
            raw, "initialization", "administrator-seed batch-seed import-manifest confirmation", False
        )
        accept = section(
            raw,
            "acceptance",
            "administrator-key-file evidence-directory verify-after-restart worker-inventory-file "
            "worker-groups worker-group-inventory-file member llm",
        )
        self.restart_proof = flag(accept, "verify-after-restart")
        self.standing = accept.get("worker-groups", {})
        need(isinstance(self.standing, dict), "WORKER_GROUPS", "Provide {group: minimumConnectedHot}.")
        for group, minimum in self.standing.items():
            need(name(group) != "chat-workers" and type(minimum) is int and 1 <= minimum <= 1000,
                 "WORKER_GROUPS", "Use separate standing groups and minima between 1 and 1000.")
        self.standing_ids = {}
        if "worker-group-inventory-file" in accept:
            expected = read_json(private(absolute(accept["worker-group-inventory-file"])))
            need(isinstance(expected, dict) and expected and expected.keys() <= self.standing.keys(),
                 "WORKER_GROUPS", "Use declared groups and lists of reviewed Worker ID hashes.")
            for group, ids in expected.items():
                need(isinstance(ids, list) and self.standing[group] <= len(ids) <= 1000
                     and all(isinstance(item, str) and re.fullmatch("[0-9a-f]{64}",item) for item in ids)
                     and len(set(ids)) == len(ids), "WORKER_GROUPS",
                     "Supply distinct lowercase SHA-256 values for the expected Worker IDs.")
                self.standing_ids[group] = sorted(ids)
        self.member = section(accept, "member", "user-id group create-if-missing", False)
        if self.member:
            flag(self.member, "create-if-missing")
        self.models = section(accept, "llm", "channel native-model playground-model", False)
        if self.member or self.models:
            need(self.member and self.models and re.fullmatch("[1-9a-z][0-9a-z]{3,8}", self.member["user-id"])
                 and name(self.member["group"]) and name(self.models["channel"])
                 and all(isinstance(self.models[k], str) and re.fullmatch(r"[A-Za-z0-9_./:-]{1,128}", self.models[k])
                         for k in ("native-model", "playground-model")),
                 "ACCEPTANCE_MEMBER", "Specify the dedicated member, group, channel and both exact model IDs.")
        self.inventory = None
        if "worker-inventory-file" in accept:
            self.inventory = read_json(private(absolute(accept["worker-inventory-file"])))
            need(
                isinstance(self.inventory, dict)
                and set(self.inventory) == {"workers", "recovery"}
                and isinstance(self.inventory["workers"], dict)
                and self.inventory["workers"]
                and isinstance(self.inventory["recovery"], list),
                "WORKER_INVENTORY",
                "Supply reviewed Worker identities.",
            )
        self.admin = private(absolute(accept["administrator-key-file"]))
        self.evidence = absolute(accept["evidence-directory"])
        self.db = section(raw, "database", "url runtime migrator root-certificate")
        self.pg = {}
        for purpose in ("runtime", "migrator"):
            login = section(self.db, purpose, "username password-file")
            self.pg[purpose] = {
                "XA_MASS_DATABASE_URL": self.db["url"],
                "XA_MASS_DATABASE_USERNAME": name(login["username"]),
                "XA_MASS_DATABASE_PASSWORD_FILE": str(private(absolute(login["password-file"]))),
                "XA_MASS_DATABASE_DEPLOYMENT_ID": self.id,
            }
            if "root-certificate" in self.db:
                self.pg[purpose]["XA_MASS_DATABASE_ROOT_CERTIFICATE"] = str(
                    absolute(self.db["root-certificate"])
                )
        need(
            self.pg["runtime"]["XA_MASS_DATABASE_USERNAME"] != self.pg["migrator"]["XA_MASS_DATABASE_USERNAME"],
            "ROLE_SEPARATION",
            "Provide separate Runtime and migration logins.",
        )
        redis = section(raw, "redis", "scope url-file")
        self.scope = redis["scope"]
        need(
            re.fullmatch("(?:profile|test)_[a-z0-9_]+", self.scope),
            "REDIS_SCOPE",
            "Use the bound profile_ or test_ scope.",
        )
        self.redis = private(absolute(redis["url-file"]))
        url = urlsplit(secret(self.redis))
        need(
            url.scheme in ("redis", "rediss")
            and url.hostname
            and re.fullmatch(r"/\d+|", url.path)
            and not url.query
            and not url.fragment,
            "REDIS_URL",
            "Use one explicit Redis service and DB.",
        )
        self.binding = dict(
            deployment=self.id,
            scope=self.scope,
            service=self.service,
            database=self.db["url"],
            redis=[url.scheme, url.hostname, url.port or 6379, url.path or "/0"],
            install=str(self.home),
            configuration=str(self.etc),
        )
        self.credentials = {
            "redis": self.redis,
            "postgres": Path(self.pg["runtime"]["XA_MASS_DATABASE_PASSWORD_FILE"]),
        }
        if "root-certificate" in self.db:
            self.credentials["root-ca"] = absolute(self.db["root-certificate"])
        self.ingress = section(
            raw,
            "ingress",
            "enabled console-host worker-host certificate-file private-key-file "
            "trust-file http-port https-port basic-groups basic-password-file trusted-sources limits acme-root provider-groups required-worker-connections required-per-credential",
        )
        self.tls = flag(self.ingress, "enabled", True)
        apps = section(raw, "applications", "llm messages batch-checks")
        self.apps = {
            k: flag(section(apps, k, "enabled", False), "enabled") for k in ("batch-checks", "messages")
        }
        llm = section(
            apps,
            "llm",
            "enabled personal-consumption managed-supply remote-supply remote-management usage "
            "host-key master-key-file candidate-count channel-id member-creation-enabled refresh-model-reference upstream-access",
            False,
        )
        self.apps["llm"] = flag(llm, "enabled")
        self.reference = None
        self.checks = [k for k in ("managed-supply", "remote-supply", "remote-management") if flag(llm, k)]
        need(
            (not self.apps["llm"] and not self.checks)
            or self.apps["llm"]
            and self.tls
            and flag(llm, "usage", True)
            and flag(llm, "personal-consumption", True)
            and ("managed-supply" in self.checks or "remote-supply" in self.checks)
            and ("remote-management" not in self.checks or "remote-supply" in self.checks),
            "LLM_REQUIREMENTS",
            "Enable HTTPS, personal consumption, Usage and the required supply modes.",
        )
        access = llm.get("upstream-access", "public-only")
        need(
            access in ("public-only", "private", "private-http")
            and ("upstream-access" not in llm or "managed-supply" in self.checks),
            "LLM_UPSTREAM_ACCESS",
            "Use public-only, private or private-http only for managed supply.",
        )
        self.limits = ingress_limits(self.ingress)
        self.providers = self.ingress.get("provider-groups", [])
        need(
            isinstance(self.providers, list)
            and len(set(self.providers)) == len(self.providers)
            and not set(self.providers) & {"chat-workers", "llm-host-managers"},
            "PROVIDER_GROUPS",
            "Declare additional Provider groups separately from XA LLM supply.",
        )
        need(
            not (self.restart_proof or self.inventory or self.member) or self.apps["llm"],
            "LLM_REQUIREMENTS",
            "LLM acceptance requires the application.",
        )

        self.groups = read_json(absolute(rt["groups-file"])) if "groups-file" in rt else {}
        need(isinstance(self.groups, dict), "GROUPS", "Provide a JSON Group registration object.")
        mass = {"scenarios": {key: {"enabled": value} for key, value in self.apps.items()}}
        if "host-config" in rt:
            overlay = yaml(self.jar, absolute(rt["host-config"]))["config"]
            section({"document": overlay}, "document", "xa")
            host = section(
                section(overlay, "xa", "mass"),
                "mass",
                "worker-assembly worker-matching project-assembly kernel-pacer scenarios task-retention task-rpc users worker-delivery",
            )
            if "scenarios" in host:
                section(host, "scenarios", "messages batch-checks llm")
            need(b"\x24{" not in canonical(host), "PLACEHOLDER", "Use literal host topology parameters.")
            if "users" in host:
                user_grants(host)
            if "task-retention" in host:
                section(
                    host,
                    "task-retention",
                    "enabled grace retention interval rpc-item-retention-enabled rpc-input-retention rpc-terminal-retention",
                )
            if "worker-delivery" in host:
                delivery = section(host, "worker-delivery", "adapter")
                instances = section(section(delivery, "adapter", "instances"), "instances", "runtime-websocket")
                section(instances, "runtime-websocket", "report-queue-capacity")
            combine(mass, host)
        self.endpoint = None
        if self.tls:
            self.endpoint = self.ingress["console-host"]
            worker = self.ingress["worker-host"]
            port = self.ingress.get("https-port", 443)
            mass["ingress"] = {"portal-origin": "https://" + self.endpoint + ("" if port == 443 else f":{port}")}
            origin = worker if port == 443 else f"{worker}:{port}"
            mass["worker-endpoints"] = {
                "endpoints": {
                    "runtime-websocket": {"public-uri": f"wss://{origin}/api/v1/worker-delivery/websocket"}
                }
            }
        self.login_providers = configure_login(raw, mass, self.credentials)
        if self.apps["llm"]:
            cfg = {
                "consumption": {"enabled": True},
                "definitions": {"enabled": True},
                "usage-enabled": True,
                "candidate-count": llm.get("candidate-count", 32),
                "remote-management-enabled": "remote-management" in self.checks,
                "member-creation-enabled": flag(llm, "member-creation-enabled", True),
            }
            if flag(llm, "refresh-model-reference"):
                self.reference = self.etc / f"models-{identity['tag']}.catalog"
                cfg["reference-file"] = str(self.reference)
            if llm.get("channel-id"):
                cfg["channel-id"] = llm["channel-id"]
            if "managed-supply" in self.checks:
                self.credentials["master"] = private(absolute(llm["master-key-file"]), 32)
                cfg["managed-supply"] = {"enabled": True, "host-key": name(llm["host-key"])}
                if "upstream-access" in llm:
                    cfg["managed-supply"]["upstream-access"] = access
            else:
                cfg["managed-supply"] = {"enabled": False}
            combine(mass["scenarios"]["llm"], cfg)
            combine(self.groups, read_json(root / "examples/xa-llm/worker-groups.json"))
            if "remote-supply" in self.checks:
                self.providers.append("chat-workers")
            if "remote-management" in self.checks:
                self.providers.append("llm-host-managers")
                combine(
                    self.groups,
                    {
                        "llm-host-managers": {
                            "attributes": {},
                            "eventCodes": ["extension.worker.llm.host.manage"],
                        }
                    },
                )
            if "chat-model-target" not in mass.get("worker-assembly", {}).get("target-pools", {}).get(
                "pools", {}
            ):
                pool = {
                    "function-name": "worker.chat.model",
                    "cooldown-until-property": "llm.cooldownUntil",
                    "dimensions": [
                        {
                            "name": "model",
                            "property-key": "chat.models",
                            "source": "worker",
                            "required": True,
                            "multi-value": True,
                        },
                        {
                            "name": "apiProvider",
                            "source": "worker",
                            "property-key": "llm.qualifiedApiProvider",
                            "required": True,
                        },
                    ],
                }
                combine(
                    mass,
                    {
                        "worker-assembly": {
                            "target-pools": {
                                "pools": {"chat-model-target": pool},
                                "groups": {"chat-workers": {"pools": {"chat-model-target": {}}}},
                            }
                        }
                    },
                )
            target = mass["worker-assembly"]["target-pools"]["pools"]["chat-model-target"]
            text_dimensions(target)
            self.text_dimensions = target["dimensions"]
        if self.providers:
            mass["worker-provider"] = {"group-ids": self.providers}
        if self.groups:
            combine(mass, {"worker-assembly": {"group-config-json": canonical(self.groups).decode()}})
        self.settings = canonical({"xa": {"mass": mass}})
        need(
            not any(
                token in self.settings for token in (b"password", b"apiKey", b"api-key", b"key-file", b"\x24{")
            ),
            "CONFIG_SECRET",
            "Use only dedicated secret file inputs.",
        )
        self.binding["ingress"] = self.tls
        self.runtime_id = digest(
            canonical(
                [
                    identity,
                    self.binding,
                    self.port,
                    self.adapter,
                    self.user,
                    self.initial_heap,
                    self.max_heap,
                    self.memory,
                    self.nofile,
                    digest(self.settings),
                    self.pg["runtime"],
                    {k: [str(v), checksum(v)] for k, v in self.credentials.items()},
                ]
            )
        )

    def env(self, role="migrator"):
        return {**ENV, **self.pg[role], "XA_MASS_REDIS_SCOPE": self.scope}
