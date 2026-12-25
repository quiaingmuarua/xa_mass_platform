"""One stopped #345 source, two real hosts and the same proof-owned Redis scope."""
import json
from pathlib import Path
import shutil
import subprocess


class Cutover:
    def __init__(self, source, importer, work, host, scope, pg, env, v429=False):
        self.v429 = v429
        self.source = source
        self.importer = importer.resolve()
        self.pg = pg
        self.work = work
        self.legacy = work / "previous"
        self.legacy.mkdir(mode=0o700)
        self.env = {**env, **pg.environment(scope, "migrator"),
                    "XA_MASS_LLM_MASTER_KEY_FILE": str(work / "master.key")}
        self.host = host
        self.scope = scope
        self.complete = False

    def before(self, command, jar):
        import yaml
        config = self.work / "inputs/llm.yaml"
        previous = self.legacy / "llm.yaml"
        overlay = yaml.safe_load(config.read_text())
        overlay["xa"]["mass"]["scenarios"]["llm"].pop("reference-file", None)
        previous.write_text(yaml.safe_dump(overlay))
        args = [str(self.source) if x == str(jar) else x.replace(config.as_uri(),previous.as_uri()) for x in command
                if not x.startswith("--xa.mass.scenarios.llm.encryption.key-file=")]
        prefix = "--xa.mass."
        common = [*args, prefix + "users.seed=" + (self.work / "users.json").as_uri(),
                prefix + f"control-plane.database-path={self.legacy}/control.sqlite",
                prefix + f"task-retention.database-path={self.legacy}/history.sqlite",
                prefix + f"scenarios.batch-checks.configuration.path={self.legacy}/batch.json",
                prefix + "scenarios.batch-checks.configuration.seed=" + (self.work / "inputs/batch-checks-configuration.json").as_uri(),
                *(prefix + f"scenarios.llm.{feature}.directory={self.legacy}/{feature}"
                  for feature in ("definitions", "consumption", "managed-supply")),
                ]
        if self.v429:
            return [*common,prefix+"scenarios.llm.default-model=flash",
                    *(prefix+f"scenarios.llm.models[{i}].id={model}"
                      for i,model in enumerate(("flash","pro","reasoning")))]
        return [*common,prefix+f"scenarios.llm.usage.database-path={self.legacy}/usage/calls.sqlite"]

    def migrate(self, activate=None):
        manifest = self.work / "migration.json"
        manifest.write_text(json.dumps(dict(deployment=self.pg.name, scope=self.scope,
            previousProviderGroups=["chat-workers","llm-host-managers"],
            controlPlane=str(self.legacy / "control.sqlite"), users=None,
            history=str(self.legacy / "history.sqlite"), batch=str(self.legacy / "batch.json"),
            usage=str(self.legacy / "usage/calls.sqlite"),
            llm=dict(hostKey=self.host, definitions=str(self.legacy / "definitions"),
                     consumption=str(self.legacy / "consumption"), supply=str(self.legacy / "managed-supply")))))
        def run(action, *extra):
            result = subprocess.run(["java","-jar",str(self.importer),action,str(manifest),*extra],
                    env=self.env,cwd=self.work,capture_output=True,text=True,timeout=90)
            if result.returncode:
                raise RuntimeError(action + " blocked " + result.stderr[-300:])
            return json.loads(next(line for line in result.stdout.splitlines() if line.startswith('{"')))
        if self.v429:
            data = json.loads(manifest.read_text())
            data["usage"] = None
            llm = data["llm"]
            llm["legacy"] = {"default-model":"flash", "models":[{"id":m} for m in ("flash","pro","reasoning")]}
            # The old Key cannot gain a second possible exit for Flash.
            llm["legacy"]["policy"] = {"members":{"root1":"lab"}, "recommended":"", "groups":{"lab":{
                "id":"lab","name":"Lab","revision":1,"description":"","enabled":True,"defaults":{},
                "channels":{"remote-a":{"scope":"selected","models":["flash","pro"]},
                            "remote-b":{"scope":"selected","models":["reasoning","flash"]}}}}}
            manifest.write_text(json.dumps(data))
            try:
                run("plan-import")
            except RuntimeError as error:
                if "key=" not in str(error) or "user=root1" not in str(error):
                    raise
            else:
                raise AssertionError("Ambiguous channel assignment accepted")
            del llm["legacy"]["policy"]
            manifest.write_text(json.dumps(data))
        plan = run("plan-import")
        if self.v429:
            assert plan["inventory"]["keys"] == 1 and plan["inventory"]["pendingApprovals"] == 2
        else:
            assert plan["inventory"]["llm.usage_calls"] >= 8
        for action in ("import", "verify"):
            assert run(action,plan["confirmation"])["inventory"] == plan["inventory"]
        if not self.v429:
            affected = self.pg.sql("UPDATE llm.usage_calls SET consumption_amount=0 "
                                   "WHERE seq=(SELECT min(seq) FROM llm.usage_calls) AND consumption_amount IS NULL")
            assert affected.strip() == "UPDATE 1"
            try:
                run("verify",plan["confirmation"])
            except RuntimeError as error:
                # The importer redacts SQL details. Verify the same source immediately before and after this single change.
                if "Migration blocked. source or target validation failed" not in str(error):
                    raise
            else:
                raise AssertionError("Accepted a backfilled legacy amount")
            self.pg.sql("UPDATE llm.usage_calls SET consumption_amount=NULL WHERE seq=(SELECT min(seq) FROM llm.usage_calls)")
            assert run("verify",plan["confirmation"])["inventory"] == plan["inventory"]
            print("PASS rejected a single invented legacy amount",flush=True)
        if activate:
            activate(manifest, plan["confirmation"])
        shutil.move(self.legacy, self.work.parent / "offline-recovery")
        (self.work / "users.json").unlink()
        self.complete = True
        print("PASS stopped source, reviewed import and exact row verification", flush=True)
