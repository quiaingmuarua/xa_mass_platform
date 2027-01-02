"""Exercise packaged import/restore against synthetic, stopped sources in a disposable PG 17."""
import hashlib
import json
import os
from pathlib import Path
import subprocess
import sys
import tempfile
from test_postgres import TestPostgres
import xa_mass_db


def envelope(folder, name, purpose, payload):
    # Use the source version's authenticated envelope format. No real secrets.
    folder.mkdir(exist_ok=True)
    writer = folder / "Fixture.java"
    writer.write_text("""
        import java.nio.file.*;
        import javax.crypto.*;
        import java.nio.ByteBuffer;
        class Fixture {
            public static void main(String[] args) throws Exception {
                var key = KeyGenerator.getInstance("AES");
                key.init(256);
                var secret = key.generateKey();
                var cipher = Cipher.getInstance("AES/GCM/NoPadding");
                cipher.init(Cipher.ENCRYPT_MODE, secret);
                cipher.updateAAD(args[1].getBytes(java.nio.charset.StandardCharsets.UTF_8));
                var data = cipher.doFinal(System.in.readAllBytes());
                Files.write(Path.of(args[0]+".key"),secret.getEncoded());
                Files.write(Path.of(args[0]+".enc"),ByteBuffer.allocate(13+data.length)
                        .put((byte)1).put(cipher.getIV()).put(data).array());
            }
        }
    """)
    subprocess.run(["java", writer, name, purpose], cwd=folder, check=True,
                   input=json.dumps(payload).encode(), timeout=45)


def prove(jar, importer):
    repo = Path(__file__).resolve().parents[2]
    with TestPostgres() as pg, tempfile.TemporaryDirectory() as tmp:
        d = Path(tmp).resolve()
        users = d / "legacy-users.json"
        original = json.loads((repo / "server_jvm/src/main/resources/users/development-directory.json").read_text(encoding="utf-8"))
        # Reconstruct the pre-V10 role definitions and separate the active and
        # withdrawn suppliers from the consumer who has a personal credential.
        original["roles"] = original["roles"][:2]
        original["roles"][1]["id"] = "operator"
        for user in original["users"]:
            if user["role"] == "member":
                user["role"] = "operator"
        for role in original["roles"]:
            role["permissions"] = [p for p in role["permissions"] if p not in
                                   ("platform.use", "platform.manage", "projects.manage", "projects.observe")]
        original["users"][0].pop("allProjects")
        original["users"].extend([dict(userId=uid, displayName=uid, role="operator", projectIds=[],
                                      workerProvider=uid == "prov1") for uid in ("prov1", "prov2")])
        os.environ.setdefault("XA_MASS_REDIS_URL", "redis://127.0.0.1:6379/15")
        users.write_text(json.dumps(original))
        batch = repo / "xa-android/config/batch-checks-configuration.json"
        channel = dict(addressMode="host", authentication="bearer", modelMapping={"flash": "flash-v1", "pro": "pro-v1"},
                       definitionRevision=1)
        envelope(d, "definitions", "xa-llm:definitions:v1", dict(schemaVersion=3, revision=4,
                 modelProviders={"lab":dict(displayName="Lab")}, makersLocked=True, defaultModel="flash",
                 actualModels={m:dict(displayName=m, modelProvider="lab", aliases=[]) for m in ("flash","pro")},
                 apiProviders={"direct":dict(displayName="Direct", **channel)}, desktopMappings={}))
        envelope(d, "supply", "xa-llm:supply:v1:local", dict(hostKey="local", schemaVersion=3, revision=2,
                 apiProviders={"test":dict(definitionId="direct",endpoint="https://example.com/v1/messages",**channel)},
                 providers={"demo":dict(apiProvider="test", enabled=False, models=["pro","flash"],
                                       apiKey="synthetic-marker", maxParallel=1)},retiredIds=["history"]))
        endpoint = hashlib.sha256(b"https://example.com/v1/messages").hexdigest()
        fields = f"xa-llm-channel-v1\ndirect\n1\nhost\n{endpoint}\nbearer\nflash\nflash-v1\npro\npro-v1\n"
        evidence = dict(definitionId="direct", endpointDigest=endpoint,
                        fingerprint="v1:" + hashlib.sha256(fields.encode()).hexdigest(), **channel)
        approvals = [dict(providerUserId=uid, hostKey="remote", apiProvider="test",
                          definitionId="direct", review=evidence) for uid in ("prov1", "prov2")]
        envelope(d, "consumption", "xa-llm:consumption:v1", dict(schemaVersion=4, revision=7,
                 policy=dict(groups={"team":dict(id="team",name="Team",description="",enabled=True,revision=1,
                             channels={"direct":dict(scope="all",models=[])},defaults={})},
                             members={"1000":"team"},recommended=""), keys={},
                 remote=dict(revision=3, approvals=approvals)))
        master = d/"master.key"
        master.write_bytes(os.urandom(32))
        master.chmod(0o600)
        scope = pg.name
        os.environ.update(pg.environment(scope, "migrator"), XA_MASS_LLM_MASTER_KEY_FILE=str(master))
        source = dict(deployment=scope, scope=scope, previousProviderGroups=["chat-workers"], controlPlane=None, users=str(users), batch=str(batch),
                      history=None, usage=None, llm=dict(hostKey="local",definitions=str(d),consumption=str(d),supply=str(d)))
        manifest = d/"migration.json"
        manifest.write_text(json.dumps(source))

        def run(action, *args, reject=False):
            p = subprocess.run(["java","-jar",importer,action,manifest,*args],
                               capture_output=True, text=True, timeout=90)
            if "synthetic-marker" in p.stdout + p.stderr:
                raise AssertionError("Secret in diagnostics")
            if reject:
                assert p.returncode != 0 and "Migration blocked" in p.stderr, action
                return
            if p.returncode:
                raise AssertionError(action + " " + p.stderr[-210:])
            return json.loads(next(line for line in p.stdout.splitlines() if line.startswith('{"')))

        manifest.write_text(json.dumps({k:v for k,v in source.items() if k != "previousProviderGroups"}))
        run("plan-import", reject=True)
        manifest.write_text(json.dumps(source))
        legacy = d/"legacy"
        envelope(legacy,"definitions","xa-llm:definitions:v1",dict(schemaVersion=1, revision=4,
                 modelProviders={"lab":dict(displayName="Lab")},
                 actualModels={m:dict(displayName=m,modelProvider="lab") for m in ("flash","pro","hidden")},
                 apiProviders={"direct":dict(displayName="Direct",**{**channel,"modelMapping":{
                     "flash":"v1","pro":"v2","hidden":"v3"}})}))
        people = {"1000":"old","1001":"old"}
        envelope(legacy,"consumption","xa-llm:consumption:v1",dict(schemaVersion=2,revision=1,
                 policy=dict(groups={"old":dict(name="Old",description="",enabled=True,
                 routes={"lab":dict(channel="direct",models=["flash","pro","hidden"])})},
                 members=people,recommended="old"),keys={"example":dict(owner="1001",hash="1"*64,
                 key=dict(keyId="example",name="Lab",revision=1,createdAt="2026-01-01T00:00:00Z"))},
                 remote=dict(revision=0,approvals=[])))
        old={"models":[dict(id="flash"),{"id":"pro","allowed-user-ids":["1000"]}],"default-model":"flash"}
        sample={**source,"llm":dict(definitions=str(legacy),consumption=str(legacy),legacy=old)}
        def review(reject):
            manifest.write_text(json.dumps(sample))
            return run("plan-import",reject=reject)
        review(True)
        def grant(group,models):
            return dict(id=group,name=group,description="",enabled=True,revision=1,defaults={},
                        channels={"direct":dict(scope="selected",models=models)})
        old["policy"]=dict(recommended="old",members=people,groups={"old":grant("old",["flash","pro"])})
        review(True)
        old["policy"]["groups"]={"old":grant("old",["flash"]),"extra":grant("extra",["flash","pro"])}
        old["policy"]["members"]={"1000":"extra","1001":"old"}
        assert review(False)["inventory"]["keys"]==1
        old["policy"]["groups"]["old"]=grant("old",["flash","hidden"])
        review(True)
        print("PASS reviewed dormant routes, split access and exact original key scope")
        manifest.write_text(json.dumps(source))
        for index in (3, 4):
            original["users"][index]["projectIds"] = ["chat"]
            users.write_text(json.dumps(original))
            run("plan-import", reject=True)
            original["users"][index]["projectIds"] = []
        print("PASS active and withdrawn mixed suppliers blocked before import")
        customer = next(user for user in original["users"] if user["userId"] == "1002")
        customer.update(role="llm-member", projectIds=["chat"])
        users.write_text(json.dumps(original))
        run("plan-import", reject=True)
        original["roles"].append(dict(id="llm-member", label="Customer", permissions=["chat.use"],
                                      taskScope="own", projectScope="assigned", home="/llm/"))
        customer["projectIds"] = ["messages"]
        users.write_text(json.dumps(original))
        run("plan-import", reject=True)
        customer["projectIds"] = ["chat"]
        users.write_text(json.dumps(original))
        print("PASS undeclared and mixed legacy member grants blocked before import")
        confirmation = run("plan-import")["confirmation"]
        run("import",confirmation)
        run("verify",confirmation)
        assert pg.sql("SELECT group_identity IS NOT NULL, multiplier_units FROM llm.user_groups g "
                      "JOIN llm.group_channels a ON g.id=a.group_id").strip()=="t|10000"
        assert pg.sql("SELECT minimum_runtime_contract FROM platform.deployment").strip()=="18"
        assert pg.sql("SELECT user_id,role_id,all_projects FROM platform.users ORDER BY 1").splitlines() == [
            "1000|admin|t", "1001|member|f", "1002|member|f", "prov1|supplier|f", "prov2|supplier|f"]
        assert pg.sql("SELECT user_id FROM llm.customers").strip()=="1002"
        assert pg.sql("SELECT project_id FROM platform.user_projects WHERE user_id='1002'").strip()=="chat"
        assert pg.sql("SELECT count(*) FROM llm.customer_agents").strip()=="0"
        assert pg.sql("SELECT user_id,worker_group_id FROM platform.user_worker_groups").strip()=="prov1|chat-workers"
        assert pg.sql("SELECT user_id, review IS NOT NULL FROM llm.remote_approvals ORDER BY 1").splitlines() == [
            "prov1|t", "prov2|f"]
        assert pg.sql("SELECT consumption_revision, approval_revision FROM llm.settings").strip() == "8|4"
        print("PASS withdrawn supplier stays pending, active supplier keeps the reviewed route")
        assert pg.sql("SELECT model FROM llm.instance_models ORDER BY ordinal").splitlines()==["flash","pro"]
        print("PASS unsorted encrypted legacy model list retains both IDs in canonical order")
        for table, change in [
            ("llm.group_channels","UPDATE llm.group_channels SET multiplier_units=0 WHERE group_id='team'"),
            ("llm.instance_models","DELETE FROM llm.instance_models WHERE model='pro'"),
            ("platform.user_projects", "DELETE FROM platform.user_projects WHERE user_id='1001' AND project_id='chat'"),
            ("platform.users","UPDATE platform.users SET access_key_sha256=repeat('1',64) WHERE user_id='1001'"),
            ("platform.users","UPDATE platform.users SET worker_provider=true WHERE user_id='prov2'"),
            ("platform.user_worker_groups","INSERT INTO platform.user_worker_groups VALUES ('prov2','unreviewed')"),
            ("batch_checks.configuration", "UPDATE batch_checks.configuration SET document=replace(document,'android-demo-workers','other-workers')"),
            ("llm.builtin_channel_protocols","UPDATE llm.builtin_channel_protocols SET endpoint='https://other.example.com/v1/messages'"),
            ("llm.builtin_channel_protocols","UPDATE llm.builtin_channel_protocols SET mapping=replace(mapping,'flash-v1','flash-v2')"),
        ]:
            pg.sql(f"CREATE TABLE public.original AS TABLE {table}; {change};")
            run("verify",confirmation,reject=True)
            if table == "platform.users":
                pg.sql("UPDATE platform.users u SET access_key_sha256=o.access_key_sha256,worker_provider=o.worker_provider "
                       "FROM public.original o WHERE o.user_id=u.user_id; DROP TABLE public.original;")
            elif table == "llm.group_channels":
                pg.sql("UPDATE llm.group_channels a SET multiplier_units=o.multiplier_units FROM public.original o "
                       "WHERE (a.group_id,a.provider)=(o.group_id,o.provider); DROP TABLE public.original;")
            elif table == "llm.builtin_channel_protocols":
                pg.sql("UPDATE llm.builtin_channel_protocols b SET endpoint=o.endpoint,mapping=o.mapping FROM public.original o "
                       "WHERE (b.channel,b.protocol)=(o.channel,o.protocol); DROP TABLE public.original;")
            else:
                pg.sql(f"DELETE FROM {table}; INSERT INTO {table} TABLE public.original; DROP TABLE public.original;")
        run("verify",confirmation)
        bad = d/"bad.json"
        bad.write_text("{}")
        for domain in ("batch", "users"):
            manifest.write_text(json.dumps({**source, domain:str(bad)}))
            run("plan-import",reject=True)
        print("PASS user grants, key, supplier flag, checks, endpoint, mapping and invalid seeds")

        def fresh():
            pg.new_database()
            os.environ["XA_MASS_DATABASE_URL"] = pg.environment(scope,"migrator")["XA_MASS_DATABASE_URL"]

        for running in (False, True):
            if running:
                pg.sql("UPDATE platform.deployment SET run_id=gen_random_uuid();")
            backup = d/str(running)
            info = xa_mass_db.backup(backup)
            fresh()
            assert xa_mass_db.restore(backup,jar=jar)["running"] is running
            assert pg.sql("SELECT user_id,worker_group_id FROM platform.user_worker_groups").strip()=="prov1|chat-workers"
        changed = json.loads(json.dumps(info))
        changed["history"][-1][-2] += 1
        for wrong in (changed, {**info,"migration":1,"validatedRank":1}):
            fresh()
            (backup/"backup.json").write_text(json.dumps(wrong))
            try:
                xa_mass_db.restore(backup,jar=jar)
            except ValueError as e:
                assert "differs from recovery point" in str(e)
            else:
                raise AssertionError("Accepted different migration history")
        print("PASS stopped/online restore, wrong rank and changed checksum")


if __name__ == "__main__":
    prove(*(Path(p).resolve() for p in sys.argv[1:]))
