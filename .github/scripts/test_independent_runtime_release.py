"""Offline regression tests for selecting release bytes and handing off to the SDK example."""

import copy
import hashlib
import io
import json
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest
from unittest.mock import patch
import zipfile

import run_independent_runtime as runner


class IndependentRuntimeReleaseTest(unittest.TestCase):
    repo = "example/platform"
    commit = "b" * 40
    version = "4.15.0"

    def setUp(self):
        temporary = tempfile.TemporaryDirectory()
        self.addCleanup(temporary.cleanup)
        self.directory = Path(temporary.name)
        self.output = self.directory / "summary.json"
        self.names = {kind: f"xa-mass-{kind}-{self.version}.zip" for kind in ("server-runtime", "worker-sdk")}
        self.blobs = {}
        for name in self.names.values():
            self.blobs[name] = name.encode()
            digest = hashlib.sha256(self.blobs[name]).hexdigest()
            self.blobs[name + ".sha256"] = f"{digest}  {name}\n".encode()

    def release(self):
        return {
            "tag_name": "v" + self.version, "id": 55, "immutable": True, "draft": False, "prerelease": False,
            "assets": [{"name": name, "state": "uploaded", "id": i,
                        "digest": "sha256:" + hashlib.sha256(data).hexdigest()}
                       for i, (name, data) in enumerate(self.blobs.items(), 1)],
        }

    def main(self, mode, *options):
        argv = [runner.__file__, mode, "--redis-url", "redis://localhost:6379/0", "--output", str(self.output),
                *options]
        with patch.object(sys, "argv", argv):
            runner.main()

    def test_latest_release_is_locked_once_and_downloads_only_locked_asset_ids(self):
        release = self.release()
        tag_sha = "a" * 40
        responses = [release, {"object": {"type": "tag", "sha": tag_sha}},
                     {"object": {"type": "commit", "sha": self.commit}}]
        assets_by_id = {asset["id"]: asset for asset in release["assets"]}
        downloaded = []

        def receive(command, stdout, stderr, check):
            self.assertTrue(check)
            self.assertEqual(["gh", "api", "-H", "Accept: application/octet-stream"], command[:-1])
            asset_id = int(command[-1].removeprefix(f"repos/{self.repo}/releases/assets/"))
            downloaded.append(asset_id)
            stdout.write(self.blobs[assets_by_id[asset_id]["name"]])

        with patch.object(runner, "github", side_effect=responses) as api, \
                patch.object(runner.subprocess, "run", side_effect=receive), \
                patch.object(runner, "run_example") as execute:
            self.main("release", "--repository", self.repo, "--scheduled")
        self.assertEqual([f"repos/{self.repo}/releases/latest", f"repos/{self.repo}/git/ref/tags/v{self.version}",
                          f"repos/{self.repo}/git/tags/{tag_sha}"], [call.args[0] for call in api.call_args_list])
        self.assertCountEqual(list(assets_by_id), downloaded)
        lock = json.loads((self.directory / "release.json").read_text())
        self.assertEqual((55, "v" + self.version, self.commit), (lock["releaseId"], lock["tag"], lock["commit"]))
        self.assertEqual({asset["name"]: {"id": asset["id"], "sha256": asset["digest"][7:]}
                          for asset in release["assets"]}, lock["assets"])
        args = execute.call_args.args
        self.assertEqual((self.version, self.commit), args[:2])
        self.assertEqual(self.output, args[-1])
        for name, path, digest in [(self.names["server-runtime"], args[2], args[3]),
                                   (self.names["worker-sdk"], args[4], args[5])]:
            self.assertEqual(name, Path(path).name)
            self.assertEqual(lock["assets"][name]["sha256"], digest)

    def test_only_a_matching_stable_immutable_release_is_accepted(self):
        for changes in [dict(draft=True), dict(prerelease=True), dict(immutable=False),
                        dict(tag_name="v4.15.1"), dict(tag_name="v4.15.0-rc1")]:
            with self.subTest(changes=changes), patch.object(runner, "github", return_value=self.release() | changes) as api:
                with self.assertRaises(ValueError):
                    runner.resolve_release(self.repo, "v" + self.version, False)
                api.assert_called_once_with(f"repos/{self.repo}/releases/tags/v{self.version}")
        with patch.object(runner, "github") as api, self.assertRaises(ValueError):
            runner.resolve_release(self.repo, "main", False)
        api.assert_not_called()

    def test_missing_duplicate_unuploaded_or_unpinned_assets_are_rejected(self):
        original = self.release()["assets"]
        cases = [original[:-1], original + [original[0]]]
        for changes in [dict(state="new"), dict(id=original[1]["id"]), dict(id="asset/path"),
                        dict(digest="sha256:invalid")]:
            altered = copy.deepcopy(original)
            altered[0].update(changes)
            cases.append(altered)
        for assets in cases:
            responses = [self.release() | {"assets": assets}, {"object": {"type": "commit", "sha": self.commit}}]
            with self.subTest(assets=assets), patch.object(runner, "github", side_effect=responses):
                with self.assertRaises(ValueError):
                    runner.resolve_release(self.repo, "", False)

    def test_archive_bytes_and_sidecar_contents_are_verified_before_launch(self):
        name = self.names["server-runtime"]
        for mismatch in ("bytes", "sidecar"):
            blobs = self.blobs.copy()
            if mismatch == "sidecar":
                self.blobs[name + ".sha256"] = b"safe-looking data that does not name the archive\n"
            release = self.release()
            bodies = self.blobs.copy()
            self.blobs = blobs
            if mismatch == "bytes":
                bodies[name] = b"truncated"
            responses = [release, {"object": {"type": "commit", "sha": self.commit}}]

            def receive(command, stdout, stderr, check):
                idx = int(command[-1].rsplit("/", 1)[1])
                stdout.write(bodies[release["assets"][idx - 1]["name"]])

            with self.subTest(mismatch=mismatch), patch.object(runner, "github", side_effect=responses), \
                    patch.object(runner.subprocess, "run", side_effect=receive), \
                    patch.object(runner, "run_example") as execute:
                with self.assertRaisesRegex(ValueError, "sidecar mismatch|asset digest mismatch"):
                    self.main("release", "--repository", self.repo, "--tag", "v" + self.version)
                execute.assert_not_called()

    def test_only_scheduled_latest_may_wait_for_first_v2_release(self):
        old = self.release() | {"tag_name": "v4.14.0"}
        with patch.object(runner, "github", return_value=old), patch.object(runner, "download") as download, \
                patch.object(runner, "run_example") as execute, patch("sys.stdout", new_callable=io.StringIO):
            self.main("release", "--repository", self.repo, "--scheduled")
            self.assertEqual({"status": "awaiting_first_sdk_v2_release"}, json.loads(self.output.read_text()))
            for options in [[], ["--tag", "v4.14.0"], ["--tag", "v4.14.0", "--scheduled"]]:
                with self.subTest(options=options), self.assertRaisesRegex(ValueError, "requires SDK v2"):
                    self.main("release", "--repository", self.repo, *options)
            download.assert_not_called()
            execute.assert_not_called()

    def candidate(self, invalid, *extra):
        options = []
        for component, schema, flag in [("server-runtime", 6, "runtime"), ("worker-sdk", 2, "sdk")]:
            root = self.names[component].removesuffix(".zip")
            path = self.directory / (root + ".zip")
            manifest = {"schemaVersion": schema, "version": self.version, "gitCommit": self.commit}
            if invalid == flag + "-identity":
                manifest["gitCommit"] = "e" * 40
            if invalid == flag + "-schema":
                manifest["schemaVersion"] = 1
            with zipfile.ZipFile(path, "w") as archive:
                archive.writestr(root + "/manifest.json", json.dumps(manifest))
                if component == "worker-sdk":
                    archive.writestr(root + "/examples/independent-runtime/run.py", "print('fixture')\n")
                    if invalid != "old-example":
                        archive.writestr(root + "/examples/independent-runtime/android_supply.py", "")
            digest = "0" * 64 if invalid == flag + "-hash" else runner.sha256(path)
            options.extend(["--" + flag + "-zip", str(path), "--" + flag + "-sha256", digest])
        self.main("candidate", "--version", self.version, "--commit", self.commit, *options, *extra)

    def test_mixed_candidate_handoff_pins_source_and_never_imports_public_credentials(self):
        extra = ["--android-serial", "emulator-5554", "--android-source", str(self.directory),
                 "--regular-seeds", "12", "--restricted-seeds", "3"]
        def done(command, *, cwd, env):
            self.assertEqual(str(self.directory.resolve()), command[command.index("--android-source") + 1])
            self.assertEqual("12", command[command.index("--regular-seeds") + 1])
            self.assertEqual("3", command[command.index("--restricted-seeds") + 1])
            self.assertNotIn("STAGING_CANARY_ACCESS_KEY", env)
            self.assertNotIn("INDEPENDENT_PROVIDER_KEY", env)
            self.assertIn("ANDROID_HOME", env)
            Path(command[command.index("--output") + 1]).write_text('{"passed":true,"stage":"complete"}')
            return subprocess.CompletedProcess(command, 0)

        with patch.dict("os.environ", {"ANDROID_HOME": "sdk", "STAGING_CANARY_ACCESS_KEY": "private",
                                       "INDEPENDENT_PROVIDER_KEY": "private"}), patch.object(runner.subprocess, "run", side_effect=done):
            self.candidate(None, *extra)
        self.assertIn("PASS", self.output.with_suffix(".md").read_text())
        with patch.object(runner.subprocess, "run") as execute, self.assertRaisesRegex(runner.InvalidInput, "predates"):
            self.candidate("old-example", *extra)
        execute.assert_not_called()
        self.assertIn("FAIL", self.output.with_suffix(".md").read_text())

    def test_candidate_handoff_requires_both_archive_hashes_and_manifest_identities(self):
        for problem in ("runtime-hash", "sdk-hash", "runtime-identity", "sdk-identity", "runtime-schema", "sdk-schema"):
            with self.subTest(problem=problem), patch.object(runner.subprocess, "run") as execute:
                with self.assertRaisesRegex(ValueError, "manifest identity mismatch|bytes differ"):
                    self.candidate(problem)
                execute.assert_not_called()
                report = json.loads(self.output.read_text())
                self.assertFalse(report["passed"])
                self.assertEqual("verify-archives", report["stage"])

        def succeed(command, **kwargs):
            Path(command[command.index("--output") + 1]).write_text('{"passed":true}')
            return subprocess.CompletedProcess(command, 0)

        with patch.dict("os.environ", {"GH_TOKEN": "private", "GITHUB_TOKEN": "private", "UNRELATED_SECRET": "private"}), \
                patch.object(runner.subprocess, "run", side_effect=succeed) as execute:
            self.candidate(None)
            execute.assert_called_once()
            self.assertEqual(sys.executable, execute.call_args.args[0][0])
            self.assertEqual("run.py", Path(execute.call_args.args[0][1]).name)
            self.assertNotIn("GH_TOKEN", execute.call_args.kwargs["env"])
            self.assertNotIn("GITHUB_TOKEN", execute.call_args.kwargs["env"])
            self.assertNotIn("UNRELATED_SECRET", execute.call_args.kwargs["env"])
            self.assertEqual({"passed": True}, json.loads(self.output.read_text()))

    def test_missing_release_writes_safe_stage_without_command_or_stderr(self):
        failure = subprocess.CalledProcessError(1, ["gh", "token-like-private"], stderr=b"private coordinates")
        with patch.object(runner, "github", side_effect=failure), self.assertRaises(subprocess.CalledProcessError):
            self.main("release", "--repository", self.repo, "--tag", "v4.15.0")
        report = json.loads(self.output.read_text())
        self.assertEqual((False, "resolve-release", 1), (report["passed"], report["stage"], report["exitCode"]))
        self.assertNotIn("private", self.output.read_text())

    def test_gcp_selects_only_the_pinned_sdk_and_never_starts_another_tag(self):
        release = self.release()
        tag = "v4.16.0"
        release["tag_name"] = tag
        for asset in release["assets"]:
            asset["name"] = asset["name"].replace(self.version, tag[1:])
        responses = [release, {"object": {"type": "commit", "sha": self.commit}}]
        args = [runner.__file__, "release", "--repository", self.repo, "--target", "gcp", "--output", str(self.output)]
        env = {"INDEPENDENT_DEPLOYMENT": json.dumps({"version": tag[1:], "gitCommit": self.commit})}
        with patch.dict("os.environ", env), patch.object(sys, "argv", args), \
                patch.object(runner, "github", side_effect=responses) as api, \
                patch.object(runner, "download", return_value=[None, None, "sdk.zip", "d"*64]) as download, \
                patch.object(runner, "run_example") as execute:
            runner.main()
            self.assertIn(f"/releases/tags/{tag}", api.call_args_list[0].args[0])
            self.assertEqual({"xa-mass-worker-sdk-4.16.0.zip", "xa-mass-worker-sdk-4.16.0.zip.sha256"},
                             set(download.call_args.args[0]["assets"]))
            self.assertEqual("gcp", execute.call_args.kwargs["target"])
            self.assertEqual((None, None), execute.call_args.args[2:4])
        for invalid in (["--tag", "v4.15.0"], ["--redis-url", "redis://localhost"]):
            with patch.dict("os.environ", env), patch.object(sys, "argv", args + invalid), \
                    patch.object(runner, "github") as api, self.assertRaises(runner.InvalidInput):
                runner.main()
            api.assert_not_called()

    def test_gcp_child_receives_only_consumer_credentials_and_no_local_services(self):
        version = "4.16.0"
        sdk = self.directory / "sdk.zip"
        root = f"xa-mass-worker-sdk-{version}"
        with zipfile.ZipFile(sdk, "w") as archive:
            archive.writestr(f"{root}/manifest.json", json.dumps(
                {"schemaVersion": 2, "version": version, "gitCommit": self.commit}))
            archive.writestr(f"{root}/examples/independent-runtime/run.py", "pass")
        env = {"GH_TOKEN": "private", "INDEPENDENT_DEPLOYMENT": "coordinates",
               "INDEPENDENT_PROVIDER_KEY": "B", "INDEPENDENT_CONSUMER_KEY": "A"}

        def done(command, *, env, cwd):
            self.assertIn("gcp", command)
            self.assertNotIn("--runtime-zip", command)
            self.assertNotIn("--redis-url", command)
            self.assertNotIn("GH_TOKEN", env)
            self.assertEqual("B", env["INDEPENDENT_PROVIDER_KEY"])
            Path(command[command.index("--output") + 1]).write_text('{"passed":true}')
            return subprocess.CompletedProcess(command, 0)

        with patch.dict("os.environ", env), patch.object(runner.subprocess, "run", side_effect=done):
            runner.run_example(version, self.commit, None, None, sdk, runner.sha256(sdk),
                               None, self.output, target="gcp")

    def test_inner_failure_preserves_only_this_attempts_report(self):
        detail = {"passed": False, "stage": "build-consumers", "knownIds": {},
                  "diagnostics": {"gradle": {"bytes": 1719, "exceptionClasses": [],
                                             "failedTask": ":caller:compileJava", "failureKind": "dependency-resolution"}}}

        def fail(command, **kwargs):
            Path(command[command.index("--output") + 1]).write_text(json.dumps(detail))
            return subprocess.CompletedProcess(command, 1)

        with patch.object(runner.subprocess, "run", side_effect=fail), self.assertRaises(runner.ExampleFailure):
            self.candidate(None)
        self.assertEqual(detail, json.loads(self.output.read_text()))
        with patch.object(runner.subprocess, "run", return_value=subprocess.CompletedProcess([], 2)), \
                self.assertRaises(runner.ExampleFailure):
            self.candidate(None)
        report = json.loads(self.output.read_text())
        self.assertEqual((False, "execute-example", 2), (report["passed"], report["stage"], report["exitCode"]))
        self.assertNotIn("knownIds", report)
        self.assertNotIn("diagnostics", report)


if __name__ == "__main__":
    unittest.main()
