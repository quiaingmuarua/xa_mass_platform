"""Distribution ABI regressions and pure-verification/consumer-build separation."""
import copy
import hashlib
import io
import json
from pathlib import Path
import sys
import tempfile
import unittest
import warnings
from unittest.mock import patch
import zipfile

sys.path.insert(0, str(Path(__file__).resolve().parents[2]))
from distribution import archive_tools as tools


def zip_bytes(files):
    output = io.BytesIO()
    with zipfile.ZipFile(output, "w") as bundle:
        for name, value in files.items():
            if name.endswith("/xa-mass"):
                name = zipfile.ZipInfo(name)
                name.external_attr = 0o100755 << 16
            bundle.writestr(name, value if isinstance(value, bytes) else str(value))
    return output.getvalue()


class ArchiveToolsTest(unittest.TestCase):
    version = "3.0.0"
    commit = "a" * 40

    def setUp(self):
        self.temporary = tempfile.TemporaryDirectory()
        self.addCleanup(self.temporary.cleanup)
        self.root = Path(self.temporary.name)

    def archive(self, kind, files):
        path = self.root / f"{kind}.zip"
        prefix = f"xa-mass-{kind}-{self.version}/"
        if kind == "server-runtime" and "payload.sha256" not in files:
            lines = [hashlib.sha256(v if isinstance(v, bytes) else v.encode()).hexdigest() + "  " + k
                     for k,v in files.items()]
            files = {**files,"payload.sha256":"\n".join(lines)}
        path.write_bytes(zip_bytes({prefix + name: value for name, value in files.items()}))
        return path

    def runtime_files(self):
        library = zip_bytes({"marker": "fixture"})
        jar = zip_bytes({
            **{f"BOOT-INF/classes/{name}": "fixture" for name in (
                "application.yaml", "application-consumer.yaml", "application-preview.yaml")},
            "BOOT-INF/lib/xa-mass-server-jvm-fixture.jar": library,
            **{f"BOOT-INF/lib/{dependency}-fixture.jar": library for dependency in
               ("postgresql", "HikariCP", "flyway-core", "flyway-database-postgresql")},
        })
        return {
            **{name: "fixture" for name in tools.DEPLOYMENT_FILES},
            "tools/xa-mass-import.jar": zip_bytes({"BOOT-INF/lib/sqlite-jdbc-fixture.jar": library}),
            **{"examples/batch-checks/" + name: ("{}" if name.endswith(".json") else "fixture")
               for name in tools.BATCH_CHECK_EXAMPLES},
            **{"examples/messages/" + name: ("{}" if name.endswith(".json") else "fixture")
               for name in tools.MESSAGES_EXAMPLES},
            **{"examples/xa-llm/" + name: ("{}" if name.endswith(".json") else "fixture")
               for name in tools.LLM_EXAMPLES},
            **{"examples/consumer-business/" + name: ("{}" if name.endswith(".json") else "fixture")
               for name in tools.CONSUMER_BUSINESS_EXAMPLES},
            **{"examples/staging-ingress/" + name: ("{}" if name.endswith(".json") else "fixture")
               for name in tools.STAGING_INGRESS_EXAMPLES},
            f"lib/xa-mass-server-jvm-{self.version}.jar": jar,
            "frontend/dist/index.html": "fixture",
            **{"frontend/dist/" + page:
               f'<meta name="xa-mass-docs-commit" content="{self.commit}">'
               '<link rel="stylesheet" href="/docs/assets/style-one.css">'
               '<script type="module" src="/docs/assets/app-one.js"></script>'
               for page in ("docs/index.html", "docs/doc/guide/first-task.html")},
            "frontend/dist/docs/assets/style-one.css": "body{}",
            "frontend/dist/docs/assets/app-one.js": "export {};",
            "frontend/dist/reference/platform-diagnostic-codes.json": json.dumps({
                "schemaVersion": 1, "version": self.version, "gitCommit": self.commit,
                "owners": [{"owner": name} for name in (
                    "server_jvm", "transport:netty-adapter", "transport:worker-core")],
            }),
            "frontend/dist/reference/openapi.json": json.dumps({
                "openapi": "3.1.0", "info": {"title": "XA Mass Runtime API"},
                "paths": {"/api/v1/tasks": {}},
                "tags": [{"name": name} for name in (
                    "Development Users", "Worker Resources", "Tasks", "Runtime View", "Worker Delivery")],
            }),
            "manifest.json": json.dumps({
                "schemaVersion": 6, "version": self.version, "gitCommit": self.commit,
                "serverJar": f"lib/xa-mass-server-jvm-{self.version}.jar", "javaVersion": 21,
                "defaultSpringProfile": "default", "springProfiles": ["default", "consumer", "preview"],
                "frontendIncluded": True,
            }),
            "THIRD_PARTY_NOTICES.md": "fixture", "LICENSE.pure-admin-thin": "fixture",
        }

    def sdk_files(self, schema=2):
        # Declare the expected publication graph independently of the verifier.
        artifacts = {
            "xa-mass-worker-delivery-contract": ("jar", [("com.google.code.gson", "gson")]),
            "xa-mass-worker-core": ("jar", [("com.xa.mass", "xa-mass-worker-delivery-contract")]),
            "xa-mass-android-worker": ("aar", [("com.xa.mass", "xa-mass-worker-core"), ("com.squareup.okhttp3", "okhttp")]),
            "xa-mass-android-capability-http": ("aar", [("com.xa.mass", "xa-mass-worker-core"), ("org.nanohttpd", "nanohttpd")]),
        }
        if schema == 2:
            artifacts.update({
                "xa-mass-java-worker": ("jar", [("com.xa.mass", "xa-mass-worker-core"), ("com.squareup.okhttp3", "okhttp")]),
                "xa-mass-runtime-client": ("jar", [("com.google.code.gson", "gson")]),
            })
        files = {"LICENSE": "fixture", "THIRD_PARTY_NOTICES.md": "fixture", "manifest.json": json.dumps({
            "schemaVersion": schema, "version": self.version, "gitCommit": self.commit, "repository": "repository",
            "artifacts": [{"groupId": "com.xa.mass", "artifactId": name, "packaging": spec[0]}
                          for name, spec in artifacts.items()],
        })}
        for name, (packaging, dependencies) in artifacts.items():
            base = f"repository/com/xa/mass/{name}/{self.version}/{name}-{self.version}"
            files[base + "." + packaging] = b"fixture"
            files[base + "-sources.jar"] = b"fixture"
            files[base + ".pom"] = "<project><dependencies>" + "".join(
                f"<dependency><groupId>{group}</groupId><artifactId>{artifact}</artifactId><version>{self.version}</version></dependency>"
                for group, artifact in dependencies) + "</dependencies></project>"
        if schema == 2:
            files.update({"examples/independent-runtime/" + name: "fixture" for name in tools.SDK_EXAMPLE_FILES})
        return files

    def simulator_archive(self, files, executable=True):
        path = self.root / "worker-simulator.zip"
        prefix = f"xa-mass-worker-simulator-{self.version}/"
        with zipfile.ZipFile(path, "w") as archive:
            for name, value in files.items():
                entry = zipfile.ZipInfo(prefix + name)
                mode = 0o755 if executable and name == "bin/xa-mass-worker-simulator" else 0o644
                entry.external_attr = (0o100000 | mode) << 16
                archive.writestr(entry, value)
        return path

    def simulator_files(self):
        files = {name: "fixture" for name in tools.SIMULATOR_FILES}
        files["acceptance/performance/run_worker_call_performance.py"] = "from reporting import lane_case_record\n"
        files["acceptance/performance/reporting.py"] = "# bundled reporting implementation\n"
        files["manifest.json"] = json.dumps({
            "schemaVersion": 3, "version": self.version, "gitCommit": self.commit, "javaVersion": 21,
            "simulatorEntry": "bin/xa-mass-worker-simulator", "roundEntry": "acceptance/finite_round.py",
            "loadedEntry": "acceptance/run_loaded.py",
            "performanceEntry": "acceptance/performance/run_worker_call_performance.py"})
        files["examples/remote-host.json"] = json.dumps({"gatewayCredentialFile": "./private/worker-access.json"})
        for jar in ("xa-mass-worker-simulator-jvm", "xa-mass-worker-core", "xa-mass-java-worker",
                    "xa-mass-worker-delivery-contract"):
            files[f"lib/{jar}-{self.version}.jar"] = b"fixture"
        for jar in ("xa-mass-worker-loaded-recovery", "xa-mass-worker-delivery-contract"):
            files[f"acceptance/loaded/lib/{jar}-{self.version}.jar"] = b"fixture"
        for jar in ("xa-mass-worker-call-performance", "xa-mass-worker-delivery-contract"):
            files[f"acceptance/performance/harness/lib/{jar}-{self.version}.jar"] = b"fixture"
        return files

    def test_simulator_kit_requires_entries_identity_and_no_private_state(self):
        original = self.simulator_files()
        tools.verify_simulator(self.simulator_archive(original), self.version)
        self.assertEqual(0, tools.main(["simulator", "--archive", str(self.simulator_archive(original)),
                                        "--version", self.version]))
        broken = []
        for missing in ("acceptance/finite_round.py", "acceptance/run_loaded.py", "acceptance/support/process_sampling.py",
                        "acceptance/support/scenario_inventory.py", "acceptance/performance/run_worker_call_performance.py",
                        "acceptance/performance/reporting.py",
                        "acceptance/performance/lane_trend.py", "acceptance/performance/diagnostics.jfc",
                        "acceptance/performance/lane-attribution.jfc",
                        f"acceptance/loaded/lib/xa-mass-worker-loaded-recovery-{self.version}.jar",
                        f"acceptance/performance/harness/lib/xa-mass-worker-call-performance-{self.version}.jar",
                        f"acceptance/performance/harness/lib/xa-mass-worker-delivery-contract-{self.version}.jar",
                        "bin/xa-mass-worker-simulator.bat", "README.md",
                        f"lib/xa-mass-java-worker-{self.version}.jar"):
            broken.append({key: value for key, value in original.items() if key != missing})
        for change in ({"version": "9.9.9"}, {"gitCommit": "short"}, {"roundEntry": "elsewhere.py"},
                       {"schemaVersion": 1}, {"schemaVersion": 2}, {"loadedEntry": "wrong.py"},
                       {"performanceEntry": "another.py"}):
            manifest = {**json.loads(original["manifest.json"]), **change}
            broken.append({**original, "manifest.json": json.dumps(manifest)})
        manifest = json.loads(original["manifest.json"])
        del manifest["performanceEntry"]
        broken.append({**original, "manifest.json": json.dumps(manifest)})
        for private in ("data/scenario-workers/g/workers-000.jsonl", "private/worker-access.json",
                        "examples/credential.json"):
            broken.append({**original, private: "{}"})
        broken.append({**original, "examples/remote-host.json": json.dumps({"keyId": "k", "secret": "s"})})
        for files in broken:
            with self.assertRaises(RuntimeError):
                tools.verify_simulator(self.simulator_archive(files), self.version)
        with self.assertRaises(RuntimeError):
            tools.verify_simulator(self.simulator_archive(original, executable=False), self.version)

    def test_self_contained_performance_entry_does_not_require_an_unused_reporter(self):
        files = self.simulator_files()
        files["acceptance/performance/run_worker_call_performance.py"] = "# self-contained immutable entry\n"
        del files["acceptance/performance/reporting.py"]
        tools.verify_simulator(self.simulator_archive(files), self.version)
        files["acceptance/performance/run_worker_call_performance.py"] = "import reporting\n"
        with self.assertRaisesRegex(RuntimeError, "reporting.py"):
            tools.verify_simulator(self.simulator_archive(files), self.version)
        files["acceptance/performance/reporting.py"] = ""
        with self.assertRaisesRegex(RuntimeError, "reporting.py"):
            tools.verify_simulator(self.simulator_archive(files), self.version)

    def test_valid_component_archives_and_sdk_build_are_independent(self):
        runtime = self.archive("server-runtime", self.runtime_files())
        sdk = self.archive("worker-sdk", self.sdk_files())
        tools.verify_runtime(runtime, self.version)
        with patch.object(tools, "consume_sdk") as consume:
            self.assertEqual(0, tools.main(["sdk", "--archive", str(sdk), "--version", self.version]))
            consume.assert_not_called()
            self.assertEqual(0, tools.main(["sdk", "--archive", str(sdk), "--version", self.version,
                                            "--consumer-project", str(self.root)]))
            consume.assert_called_once_with(sdk.resolve(), self.version, self.root.resolve())

    def test_operator_links_resolve_inside_the_release_without_a_checkout(self):
        files = self.runtime_files()
        files["DEPLOY.md"] = "## Accept\n[template](templates/deployment.yaml)"
        guide = "examples/xa-llm/README.md"
        files[guide] = "[steps](../../DEPLOY.md#accept)\n```sh\n[fixture](missing)\n```"
        tools.verify_runtime(self.archive("server-runtime", files), self.version)
        for link in ("../../distribution/server/README.md", "../../DEPLOY.md#typo",
                     "../../../README.md", "file:///etc/hosts"):
            with self.subTest(link=link), self.assertRaisesRegex(ValueError, "Broken operator link"):
                files[guide] = f"[steps]({link})"
                tools.verify_runtime(self.archive("server-runtime", files), self.version)

    def test_runtime_rejects_identity_and_packaging_regressions(self):
        original = self.runtime_files()
        for field, value in (("schemaVersion", 5), ("version", "2.0.0"), ("gitCommit", "short"),
                             ("springProfiles", ["default", "agentforge", "preview"])):
            with self.subTest(field=field):
                files = copy.deepcopy(original)
                manifest = json.loads(files["manifest.json"])
                manifest[field] = value
                files["manifest.json"] = json.dumps(manifest)
                with self.assertRaises(ValueError):
                    tools.verify_runtime(self.archive("server-runtime", files), self.version)
        with self.assertRaisesRegex(ValueError, "payload index"):
            tools.verify_runtime(self.archive("server-runtime", {**original,"payload.sha256":"bad"}), self.version)
        self.assertIn("tools/xa_llm_reference.py", tools.DEPLOYMENT_TOOLS)
        for filename in ("frontend/dist/index.html", "manifest.json", "tools/xa-mass-import.jar", *tools.DEPLOYMENT_FILES):
            files = copy.deepcopy(original)
            del files[filename]
            with self.assertRaises(ValueError):
                tools.verify_runtime(self.archive("server-runtime", files), self.version)
        with self.assertRaises(ValueError):
            tools.verify_runtime(self.archive("server-runtime", {**original, "../escaped": "fixture"}), self.version)
        with self.assertRaisesRegex(ValueError, "Python production artifact"):
            tools.verify_runtime(self.archive("server-runtime", {**original, "tools/test_postgres.py": "x"}), self.version)
        jar = f"lib/xa-mass-server-jvm-{self.version}.jar"
        raw = io.BytesIO(original[jar])
        with zipfile.ZipFile(raw, "a") as archive:
            archive.writestr("BOOT-INF/lib/sqlite-jdbc-fixture.jar", b"unexpected")
        with self.assertRaisesRegex(ValueError, "exclude legacy"):
            tools.verify_runtime(self.archive("server-runtime", {**original, jar:raw.getvalue()}), self.version)

    def test_runtime_examples_are_explicit_and_contain_no_saved_state(self):
        original = self.runtime_files()
        for directory, examples in (("batch-checks", tools.BATCH_CHECK_EXAMPLES), ("messages", tools.MESSAGES_EXAMPLES),
                                    ("consumer-business", tools.CONSUMER_BUSINESS_EXAMPLES),
                                    ("xa-llm", tools.LLM_EXAMPLES),
                                    ("staging-ingress", tools.STAGING_INGRESS_EXAMPLES)):
            for name in examples:
                with self.subTest(missing=directory + "/" + name):
                    files = dict(original)
                    del files["examples/" + directory + "/" + name]
                    with self.assertRaisesRegex(ValueError, "examples"):
                        tools.verify_runtime(self.archive("server-runtime", files), self.version)
        for filename in ("configuration.json.lock", "configuration.json.tmp", "data/configuration.json"):
            with self.subTest(runtime_state=filename), self.assertRaisesRegex(ValueError, "runtime data"):
                tools.verify_runtime(self.archive("server-runtime", {**original, "examples/batch-checks/" + filename: "{}"}), self.version)
        with self.assertRaisesRegex(ValueError, "application configuration"):
            tools.verify_runtime(self.archive("server-runtime", {**original, "examples/batch-checks/application.yaml": "fixture"}), self.version)
        for filename in ("configuration.json.lock", "configuration.json.tmp", "data/configuration.json", "private/users.json"):
            with self.subTest(consumer_state=filename), self.assertRaisesRegex(ValueError, "runtime data"):
                tools.verify_runtime(self.archive("server-runtime", {**original, "examples/consumer-business/" + filename: "{}"}), self.version)
        with self.assertRaisesRegex(ValueError, "application configuration"):
            tools.verify_runtime(self.archive("server-runtime", {**original, "examples/consumer-business/application.yaml": "fixture"}), self.version)
        with self.assertRaisesRegex(ValueError, "runtime data"):
            tools.verify_runtime(self.archive("server-runtime", {**original, "examples/xa-llm/provider.key": "private"}), self.version)
        for filename in ("run.py", "examples/staging-ingress/extra.py", "examples/staging-ingress/staging_ingress/proof.py"):
            with self.subTest(unexpected_python=filename), self.assertRaisesRegex(ValueError, "Python production"):
                tools.verify_runtime(self.archive("server-runtime", {**original, filename: "fixture"}), self.version)
        with self.assertRaisesRegex(ValueError, "runtime data"):
            tools.verify_runtime(self.archive("server-runtime", {**original,
                "examples/staging-ingress/private/worker-access.json": "{}"}), self.version)

    def test_runtime_requires_documentation_pages_and_their_actual_assets(self):
        original = self.runtime_files()
        for filename in ("docs/index.html", "docs/doc/guide/first-task.html",
                         "docs/assets/style-one.css", "docs/assets/app-one.js"):
            with self.subTest(missing=filename):
                files = dict(original)
                del files["frontend/dist/" + filename]
                with self.assertRaisesRegex(ValueError, "Missing documentation"):
                    tools.verify_runtime(self.archive("server-runtime", files), self.version)

    def test_runtime_rejects_stale_docs_and_wrong_asset_base(self):
        original = self.runtime_files()
        page = "frontend/dist/docs/doc/guide/first-task.html"
        for old, replacement, message in (
                (self.commit, "b" * 40, "Documentation build identity mismatch"),
                ("/docs/assets/app-one.js", "/assets/app-one.js", "escapes /docs/")):
            with self.subTest(replacement=replacement):
                files = dict(original)
                files[page] = files[page].replace(old, replacement)
                with self.assertRaisesRegex(ValueError, message):
                    tools.verify_runtime(self.archive("server-runtime", files), self.version)

    def test_runtime_accepts_generated_empty_optional_stylesheet(self):
        files = self.runtime_files()
        files["frontend/dist/docs/assets/style-one.css"] = b""
        tools.verify_runtime(self.archive("server-runtime", files), self.version)

    def test_sdk_schema_matches_publications_and_current_candidate_requires_v2(self):
        for schema, other in [(1, 2), (2, 1)]:
            with self.subTest(schema=schema):
                files = self.sdk_files(schema)
                archive = self.archive("worker-sdk", files)
                tools.verify_sdk(archive, self.version, expected_schema=schema)
                with self.assertRaisesRegex(RuntimeError, "schema"):
                    tools.verify_sdk(archive, self.version, expected_schema=other)
                manifest = json.loads(files["manifest.json"])
                manifest["schemaVersion"] = other
                files["manifest.json"] = json.dumps(manifest)
                with self.assertRaisesRegex(RuntimeError, "artifacts"):
                    tools.verify_sdk(self.archive("worker-sdk", files), self.version)

    def test_sdk_v2_requires_packaged_example_and_consumable_java_publications(self):
        files = self.sdk_files()
        no_runner = dict(files)
        del no_runner["examples/independent-runtime/run.py"]
        cached = {**files, "examples/independent-runtime/.gradle/cache.bin": "unexpected"}
        java_pom = next(name for name in files if "/xa-mass-java-worker/" in name and name.endswith(".pom"))
        client_pom = next(name for name in files if "/xa-mass-runtime-client/" in name and name.endswith(".pom"))
        wrong_version = {**files, java_pom: files[java_pom].replace(f"<version>{self.version}</version>", "<version>0.0.0</version>")}
        no_gson = {**files, client_pom: files[client_pom].replace("<artifactId>gson</artifactId>", "<artifactId>missing</artifactId>")}
        for altered, reason in [(no_runner, "missing independent"), (cached, "Unexpected independent"),
                                (wrong_version, "different version"), (no_gson, "lost Gson")]:
            with self.subTest(reason=reason), self.assertRaisesRegex(RuntimeError, reason):
                tools.verify_sdk(self.archive("worker-sdk", altered), self.version)

    def test_sdk_rejects_invalid_identity_missing_sources_and_lost_transitive_dependency(self):
        original = self.sdk_files()
        for field, value in (("version", "2.0.0"), ("gitCommit", "short")):
            files = copy.deepcopy(original)
            manifest = json.loads(files["manifest.json"])
            manifest[field] = value
            files["manifest.json"] = json.dumps(manifest)
            with self.assertRaises(RuntimeError):
                tools.verify_sdk(self.archive("worker-sdk", files), self.version)
        for suffix in ("-sources.jar", ".pom"):
            files = copy.deepcopy(original)
            target = next(name for name in files if name.endswith(suffix))
            if suffix == ".pom":
                files[target] = "<project/>"
            else:
                del files[target]
            with self.assertRaises(RuntimeError):
                tools.verify_sdk(self.archive("worker-sdk", files), self.version)
        with self.assertRaises(RuntimeError):
            tools.verify_sdk(self.archive("worker-sdk", {**original, "../escaped": "fixture"}), self.version)

    def test_provider_release_requires_the_local_tls_gateway_in_the_external_example(self):
        self.version = "4.16.0"
        files = self.sdk_files()
        with self.assertRaisesRegex(RuntimeError, "missing independent"):
            tools.verify_sdk(self.archive("worker-sdk", files), self.version)
        for name in ("__init__.py", "gateway.py", "renderer.py"):
            files["examples/independent-runtime/staging_ingress/" + name] = "fixture"
        tools.verify_sdk(self.archive("worker-sdk", files), self.version)

    def test_mixed_supply_release_contains_the_runner_and_business_callers(self):
        self.version = "4.17.0"
        files = self.sdk_files()
        prefix = "examples/independent-runtime/"
        files.update({prefix + name: "fixture" for name in tools.PROVIDER_GATEWAY_FILES | tools.MIXED_PROVIDER_FILES})
        tools.verify_sdk(self.archive("worker-sdk", files), self.version)
        for name in tools.MIXED_PROVIDER_FILES:
            with self.subTest(missing=name), self.assertRaisesRegex(RuntimeError, "missing independent"):
                tools.verify_sdk(self.archive("worker-sdk", {k: v for k, v in files.items() if k != prefix + name}), self.version)

    def test_corrupt_archives_are_rejected(self):
        archive = self.root / "broken.zip"
        archive.write_bytes(b"not a zip")
        for verify in (tools.verify_runtime, tools.verify_sdk):
            with self.subTest(verify=verify.__name__), self.assertRaises(zipfile.BadZipFile):
                verify(archive, self.version)

    def test_runtime_rejects_duplicate_and_symlink_members(self):
        for duplicate in (True, False):
            with self.subTest(duplicate=duplicate):
                archive = self.archive("server-runtime", self.runtime_files())
                with zipfile.ZipFile(archive, "a") as bundle, warnings.catch_warnings():
                    warnings.simplefilter("ignore", UserWarning)
                    name = f"xa-mass-server-runtime-{self.version}/manifest.json"
                    if duplicate:
                        bundle.writestr(name, "{}")
                    else:
                        link = zipfile.ZipInfo(name + ".link")
                        link.create_system = 3
                        link.external_attr = 0o120777 << 16
                        bundle.writestr(link, "../outside")
                with self.assertRaisesRegex(ValueError, "unsafe or duplicate"):
                    tools.verify_runtime(archive, self.version)


if __name__ == "__main__":
    unittest.main()
