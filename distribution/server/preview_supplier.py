"""Local Scenario Preview only. Use the normal Provider gateway and directory API."""
from dataclasses import replace
import json
import os
from pathlib import Path
import secrets
import subprocess
import yaml

from staging_ingress.gateway import Gateway
from staging_ingress.renderer import render

INFERENCE = "chat-workers"
MANAGEMENT = "llm-host-managers"
SUPPLIER = "supply01"
HOST = "preview-chat"
BASE = "/llm"


def private_file(path, value):
    with os.fdopen(os.open(path, os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600), "w", encoding="utf-8") as out:
        out.write(value if isinstance(value, str) else json.dumps(value))
    return path


class PreviewSupplier:
    def __init__(self, run, admin):
        self.admin = admin
        self.private = run.chat_private
        self.state = run.settings["work"] / "data/preview-supplier"
        self.state.mkdir(mode=0o700, parents=True, exist_ok=True)
        simulator = run.settings["java_config"]
        basic = ("preview", secrets.token_urlsafe(32))
        self.gateway = g = Gateway(self.private / "gateway", run.port, run.settings["adapter_port"],
                                   worker_groups=tuple(simulator["workerGroups"]), legacy_credentials=(basic,))
        count = sum(simulator["startupPlan"]["workerCounts"].values())
        g.config = replace(g.config, provider_groups=(INFERENCE, MANAGEMENT),
                           worker_connections=max(2048, 4 * count + 256),
                           worker_connection_limit=max(count, 100), worker_total_connection_limit=max(200, count+32),
                           worker_requests_per_second=max(100, count // 2), worker_request_burst=max(200, count*2))
        g.configuration.write_text(render(g.config), encoding="utf-8")
        trust = self.private / "trust.p12"
        subprocess.run(["keytool", "-importcert", "-noprompt", "-alias", "preview", "-file", str(g.ca_file),
                        "-keystore", str(trust), "-storepass", "changeit"], check=True, timeout=20, capture_output=True)
        self.java = ["-Djavax.net.ssl.trustStore=" + str(trust), "-Djavax.net.ssl.trustStorePassword=changeit"]
        credential = private_file(self.private / "simulator.key", dict(keyId=basic[0], secret=basic[1]))
        simulator.update(runtimeApiBaseUrl=g.worker_url, gatewayCredentialFile=str(credential))
        # Keep the catalog-only preview profile for assembly proofs. Executable supply uses definitions.
        source = run.root / ("build/preview" if run.settings["source"] else "")
        cfg = yaml.safe_load((source / "config/application-preview.yaml").read_text(encoding="utf-8"))
        mass = cfg["xa"]["mass"]
        mass["worker-provider"] = {"group-ids": [INFERENCE, MANAGEMENT]}
        mass["scenarios"]["llm"] = {"enabled": True, "definitions": {"enabled": True},
                                    "consumption": {"enabled": True}, "remote-management-enabled": True,
                                    "member-creation-enabled": not (run.settings.get("chat_upstream") or run.settings.get("chat_reference"))}
        pool = mass["worker-assembly"]["target-pools"]["pools"]["chat-model-target"]
        pool["dimensions"].append({"name": "apiProvider", "source": "worker",
                                   "property-key": "llm.qualifiedApiProvider", "required": True})
        groups = json.loads(mass["worker-assembly"]["group-config-json"])
        groups[MANAGEMENT] = {"attributes": {}, "eventCodes": ["extension.worker.llm.host.manage"]}
        mass["worker-assembly"]["group-config-json"] = json.dumps(groups)
        self.config = private_file(self.private / "preview.yaml", yaml.safe_dump(cfg))
        self.java_host = ["java", *self.java, "-XX:ActiveProcessorCount=2", "-Xmx128m", "-jar", str(run.chat_jar)]

    def api(self, path, data=None, method=None, key=None):
        code, raw, _ = self.gateway.request("localhost", method or ("POST" if data is not None else "GET"),
            "/api/v1" + path, key or self.admin, headers={"Content-Type": "application/json"},
            body=json.dumps(data).encode() if data is not None else None)
        if code not in (200, 201):
            raise RuntimeError(f"Preview API failed at {path} (HTTP {code})")
        return json.loads(raw) if raw else None

    def account(self, user, groups):
        credential = self.state / (user + ".key")
        if not any(row["userId"] == user for row in self.api("/users")):
            if credential.exists():
                raise RuntimeError("Use the Preview work directory bound to this database")
            self.api("/users", dict(userId=user, displayName=user, role="supplier", projectIds=[]))
            self.api(f"/users/{user}/worker-groups", dict(workerGroupIds=groups), "PUT")
            private_file(credential, self.api(f"/users/{user}/access-key", method="POST")["accessKey"])
        # Never take over another account, rotate credentials or restore revoked access at restart.
        if not credential.is_file():
            raise RuntimeError("Missing retained Preview Supplier credential for " + user)
        owner = self.api("/me", key=credential.read_text().strip())
        if (owner["userId"] != user or set(owner["role"]["permissions"]) != {"workers.provide"}
                or owner["projectIds"] or not set(groups).issubset(owner["workerGroupIds"])):
            raise RuntimeError("Check Preview Supplier identity and Worker grants for " + user)
        return credential

    def configure(self, providers):
        supplier = self.account(SUPPLIER, [INFERENCE])
        definitions = BASE + "/supply/definitions"
        def define(kind, bucket, name, **fields):
            data = self.api(definitions)
            if name not in data[bucket]:
                data = self.api(definitions + "/" + kind,
                    dict(revision=data["revision"], operation="create", id=name, **fields))
            return data[bucket][name]

        channels, instances = {}, {}
        define("model-providers", "modelProviders", "preview", displayName="Preview")
        for name, spec in providers.items():
            model, = spec["models"]
            define("models", "actualModels", model, modelProvider="preview", displayName=model)
            keys = spec.get("apiKeys")
            mapping = {model: model}
            auth = "bearer" if keys else "none"
            protocols = dict(anthropic_messages=dict(addressMode="host", authentication=auth, modelMapping=mapping))
            definition = define("channels", "apiProviders", name, displayName=name, protocols=protocols)
            routes = definition["protocols"]
            route = routes.get("anthropic_messages", {})
            if (len(routes) != 1 or route.get("addressMode") != "host"
                    or route.get("modelMapping") != mapping or route.get("authentication") != auth):
                raise RuntimeError("Check the existing Preview channel " + name)
            channels[name] = dict(definitionId=name, definitionRevision=definition["definitionRevision"],
                                  addressMode="host", modelMapping=mapping, authentication=auth, endpoint=spec["endpoint"])
            for i, client in enumerate(spec["clientWorkerKeys"]):
                seat = dict(apiProvider=name, models=[model], maxParallel=1,
                            awaitHealth=spec["awaitHealth"], clientWorkerKeys=[client])
                if keys:
                    seat["apiKeyFile"] = private_file(self.private / (client+".key"),
                                                       keys[i] if isinstance(keys,list) else keys).name
                instances[client] = seat
        return dict(requireQualifiedChannels=True, hostKey=HOST, runtimeApiBaseUrl=self.gateway.worker_url,
                    providerAccessKeyFile=str(supplier), statusFile="worker-status.json",
                    apiProviders=channels, providers=instances)

    def approve(self, config):
        command = [*self.java_host, "--config", str(config)]
        report = json.loads(subprocess.check_output([*command, "--check", "--channel-review"], timeout=30))
        path = BASE + "/supply/approvals"
        for local, review in report["apiProviders"].items():
            current = self.api(path)
            prior = next((a for a in current["approvals"] if a["providerUserId"] == SUPPLIER
                          and a["hostKey"] == HOST and a["apiProvider"] == local), None)
            if prior is None:
                self.api(path, dict(revision=current["revision"], providerUserId=SUPPLIER,
                                    hostKey=HOST, apiProvider=local, definitionId=review["definitionId"], review=review))
            elif prior.get("review") != review:
                raise RuntimeError("Preview channel changed. Review the existing approval for " + local)
        return command
