"""A synthetic GitHub exchange, with no subprocesses or credentials."""
import argparse
import copy
import json
from pathlib import Path
import tempfile
import unittest
from unittest.mock import patch

import release as cli
import prepare_release as p


class Handoff(unittest.TestCase):
    def setUp(self):
        self.repo = "example/xa"
        self.commit = "a"*40
        self.opts = argparse.Namespace(repository=self.repo, version="5.5.0", command="publish",
                                       commit=None, run_id=None, wait=0)
        self.run = dict(head_sha=self.commit, id=401, run_attempt=1, status="completed",
                        conclusion="success", html_url="https://example.com/401", display_title="Release v5.5.0",
                        event="workflow_dispatch", path=".github/workflows/proof-ci.yml")
        self.receipt = dict(schemaVersion=1, repository=self.repo, version=self.opts.version, gitCommit=self.commit,
                            proofRunId=401, proofAttempt=1, runtimeAttempt=1, serverJarSha256="d"*64,
                            files={k: cli.sha(k.encode()) for k in cli.archives(self.opts.version)})
        self.receipt["upgrade"] = dict(
            schemaVersion=1, producerAttempt=1, passed=True, cleanup=True, noChange=True,
            assetContinuity=True, calls=2, recoveryPoints=1,
            source=dict(version="5.4.0", releaseId=7, commit="1"*40, sha256="2"*64),
            target=dict(version=self.opts.version,commit=self.commit,
                        sha256=self.receipt["files"]["xa-mass-server-runtime-5.5.0.zip"]))
        hashes = dict(self.receipt["files"])
        hashes[p.receipt_name(self.opts.version)] = cli.sha(p.receipt_bytes(self.receipt))
        hashes.update({name+".sha256": cli.sha(f"{h}  {name}\n".encode()) for name, h in hashes.items()})
        self.draft = dict(id=9, draft=True, tag_name="v5.5.0", html_url="https://example.com/9",
                          body=p.notes("checked", dict(self.run,upgrade_from="v5.4.0"), self.commit),
                          assets=[dict(name=k, state="uploaded", size=1, digest="sha256:"+v)
                                  for k,v in hashes.items()])
        self.releases = []
        self.tagged = None
        self.proofs = [self.run]
        self.builders = []
        self.tip = self.commit
        self.writes = []
        for module, field, fn in [
            (cli,"tag_commit",lambda *args:self.tagged),
            (cli,"paged",lambda *args:self.releases),
            (cli,"remote_text",self.remote_text),
            (cli,"runs",self.runs),
            (cli,"api",self.get),
            (cli,"download",lambda *args:p.receipt_bytes(self.receipt)),
            (cli,"gh",self.write),
            (p,"find_run",lambda *args,**kw:(self.run,[])),
            (p,"verified_release",lambda *args,**kw:({},self.receipt)),
            (p,"verify_tag",lambda *args:None),
        ]:
            mock = patch.object(module, field, fn)
            mock.start()
            self.addCleanup(mock.stop)

    def get(self, endpoint):
        if endpoint.endswith("/heads/main"):
            return {"object":{"sha":self.tip}}
        if "/compare/" in endpoint:
            return {"status":"ahead"}
        if endpoint.endswith("/runs/401"):
            return self.run
        self.fail(endpoint)

    def remote_text(self, repo, path, commit):
        self.assertEqual(self.commit, commit)
        if path.endswith(".json"):
            return json.dumps(dict(version="5.5.0", upgradeFrom="v5.4.0"))
        return "checked"

    def runs(self, repo, workflow, query):
        return self.builders if workflow == "release-server-runtime" else self.proofs

    def write(self, *args):
        self.writes.append(args[:2])
        if args[:2] == ("workflow","run"):
            self.assertIn("release_commit="+self.commit, args)
            return "https://github.com/example/xa/actions/runs/401"
        if args[:2] == ("api","--method"):
            self.assertIn("sha="+self.commit,args)
            self.tagged = self.commit
            self.builders = [dict(id=9, status="completed", head_branch="v5.5.0")]
            self.releases = [self.draft]
        elif args[:2] == ("release","edit"):
            self.draft.update(draft=False,immutable=True)
        elif args[:2] != ("run","rerun"):
            self.fail(args[:2])

    def test_status_read_only_then_prepare_then_publish_once(self):
        self.opts.command = "status"
        self.assertEqual("candidate_verified",cli.execute(self.opts)["stage"])
        self.assertFalse(self.writes)
        self.opts.command = "prepare"
        self.assertEqual("draft_ready",cli.execute(self.opts)["stage"])
        self.assertEqual([("api","--method")], self.writes)
        self.opts.command = "publish"
        self.assertEqual("published",cli.execute(self.opts)["stage"])
        self.proofs.clear()
        self.assertEqual("no_change",cli.execute(self.opts)["stage"])
        self.assertEqual([("api","--method"),("release","edit")],self.writes)

    def test_fresh_operator_reads_published_coordinates_without_expiring_ci_artifacts(self):
        self.tagged = self.commit
        self.releases = [dict(self.draft, draft=False, immutable=True)]
        self.proofs.clear()
        self.opts.command = "status"
        self.opts.version = "v5.5.0"
        with patch.object(cli, "download", return_value=p.receipt_bytes(self.receipt)) as download:
            result = cli.execute(self.opts)
            download.assert_called_once()
        self.assertEqual(("published","v5.5.0","5.5.0",401,1,"v5.4.0",14),
                         tuple(result[k] for k in ("stage","tag","version","proofRunId","proofAttempt",
                                                   "upgradeFrom","assetsVerified")))
        self.assertEqual(self.receipt["upgrade"], result["upgrade"])
        self.assertFalse(self.writes)
        for invalid in ("vv5.5.0", "v5.5", "v5.5.0-rc1"):
            self.opts.version = invalid
            with self.assertRaisesRegex(ValueError, "major.minor.patch"):
                cli.execute(self.opts)

    def test_partial_draft_conflict_stops_before_builder_rerun(self):
        self.tagged = self.commit
        self.builders = [dict(id=9, status="completed", head_branch="v5.5.0")]
        for index in (0, -1):
            partial = copy.deepcopy(self.draft)
            del partial["assets"][2]
            partial["assets"][index]["digest"] = "sha256:"+"0"*64
            self.releases = [partial]
            with self.assertRaisesRegex(ValueError, "mismatch"):
                cli.execute(self.opts)
        self.assertFalse(self.writes)

    def test_pinned_dispatch_and_no_duplicate_or_failed_retry(self):
        self.proofs = []
        self.assertEqual(401,cli.execute(self.opts)["proofRunId"])
        self.proofs = [self.run]
        self.run["status"]="queued"
        self.tip = "c"*40
        self.opts.commit = self.opts.run_id = None
        seen = cli.execute(self.opts)
        self.assertEqual(("proof_running",self.commit), (seen["stage"],seen["commit"]))
        self.run.update(status="completed",conclusion="failure")
        self.assertEqual("proof_failed", cli.execute(self.opts)["stage"])
        self.assertEqual([("workflow","run")],self.writes)

    def test_partial_draft_resumes_original_builder_only(self):
        self.draft["assets"].pop()
        self.assertEqual("wait_for_tag_workflow",cli.execute(self.opts)["nextAction"])
        self.assertEqual([("api","--method"),("run","rerun")],self.writes)

    def test_refuses_different_commit_and_stale_proof(self):
        self.opts.commit=self.commit
        self.tagged="b"*40
        with self.assertRaisesRegex(ValueError,"Tag points"):
            cli.execute(self.opts)
        self.tagged=None
        self.opts.run_id=401
        self.proofs.append(dict(self.run,id=402))
        with self.assertRaisesRegex(ValueError,"latest proof"):
            cli.execute(self.opts)
        self.assertFalse(self.writes)

    def test_refuses_modified_asset_sidecar_or_notes(self):
        self.tagged=self.commit
        for index in [0,-1,None]:
            draft=copy.deepcopy(self.draft)
            if index is None:
                draft["body"]="incorrect"
            else:
                draft["assets"][index]["digest"]="sha256:"+"1"*64
            self.releases=[draft]
            with self.assertRaises(ValueError):
                cli.execute(self.opts)
        self.assertFalse(self.writes)

    def test_public_read_rejects_missing_or_misdirected_upgrade_proof(self):
        published = dict(self.draft, draft=False, immutable=True)
        for update in (None,dict(target={}),dict(producerAttempt=3),dict(calls=1)):
            receipt = copy.deepcopy(self.receipt)
            if update is None:
                receipt.pop("upgrade")
            else:
                receipt["upgrade"].update(update)
            with self.assertRaisesRegex(ValueError, "upgrade"):
                cli.verify_assets(self.repo, published, self.opts.version, self.commit,receipt)

    def test_simulator_is_compared_to_producer_not_just_its_manifest(self):
        with tempfile.TemporaryDirectory() as tmp:
            sim = Path(tmp)/"xa-mass-worker-simulator-5.5.0.zip"
            sim.write_bytes(sim.name.encode())
            p.verify_candidate_files([sim],self.receipt)
            sim.write_bytes(b"different")
            with self.assertRaisesRegex(ValueError,"simulator"):
                p.verify_candidate_files([sim],self.receipt)


if __name__ == "__main__":
    unittest.main()
