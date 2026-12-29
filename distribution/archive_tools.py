"""Distribution-owned Runtime, Worker SDK, Worker Simulator kit and Preview archive verification."""
from __future__ import annotations

import argparse
import ast
import hashlib
import importlib.util
import io
import json
import os
import posixpath
from pathlib import Path, PurePosixPath
import re
import stat
import subprocess
import tempfile
import zipfile
from html.parser import HTMLParser
from urllib.parse import unquote, urljoin, urlsplit
from xml.etree import ElementTree


def _runtime_require(condition: bool, message: str) -> None:
    if not condition:
        raise ValueError(message)


DEPLOYMENT_TOOLS = {"tools/xa_mass_db.py", "tools/verify_upgrade.py", "tools/xa_llm_reference.py",
                    "tools/member_calls.py", "tools/xa_llm_member.py", "tools/xa_llm_probe.py", "tools/batch_checks_upgrade.py"} | {
    f"tools/deployment/{name}.py" for name in ("cli", "common", "config", "database", "host", "pipeline", "verify", "business")
}
DEPLOYMENT_FILES = DEPLOYMENT_TOOLS | {"tools/POSTGRESQL.md", "xa-mass", "DEPLOY.md", "templates/deployment.yaml"}


HOST_CONFIGURATIONS = {"application.yaml",
                       "application-consumer.yaml", "application-preview.yaml"}
BATCH_CHECK_EXAMPLES = {"README.md", "batch-checks-runtime.yaml", "worker-groups.json", "batch-checks-configuration.json"}
MESSAGES_EXAMPLES = {"README.md", "messages-runtime.yaml", "worker-groups.json"}
LLM_EXAMPLES = {"README.md", "runtime.yaml", "worker-groups.json",
                "high-concurrency.yaml", "high-concurrency.ingress.json"}
CONSUMER_BUSINESS_EXAMPLES = {"README.md", "runtime.yaml", "worker-groups.json", "batch-checks-configuration.json"}
STAGING_INGRESS_EXAMPLES = {"README.md", "deployment.example.json",
                          "staging_ingress/__init__.py", "staging_ingress/__main__.py",
                          "staging_ingress/renderer.py"}
DOCUMENTATION_PAGES = ("docs/index.html", "docs/doc/guide/first-task.html")


def verify_operator_links(runtime: zipfile.ZipFile, root: str, names: set[str]) -> None:
    """Resolve the operator guides' inline links against the ZIP, never a checkout."""
    guides = {}
    for name in names:
        if name in {f"{root}/DEPLOY.md", f"{root}/tools/POSTGRESQL.md"} or (
            name.startswith(f"{root}/examples/") and name.endswith(".md")
        ):
            source = runtime.read(name).decode("utf-8")
            guides[name] = re.sub(r"(?ms)^```.*?^```[^\n]*", "", source)
    for name, text in guides.items():
        for href in re.findall(r"\[[^\]\n]*\]\(([^\s)]+)\)", text):
            url = urlsplit(href)
            if url.scheme in ("https", "http", "mailto"):
                continue
            path = unquote(url.path)
            target = posixpath.normpath(posixpath.join(posixpath.dirname(name), path)) if path else name
            reason = f"Broken operator link in {name}: {href}"
            _runtime_require(not url.scheme and not url.netloc and target in names
                             and target.startswith(root + "/"), reason)
            if url.fragment and target in guides:
                headings = re.findall(r"^#{1,6}\s+(.+)$", guides[target], re.MULTILINE)
                anchors = {re.sub(r"[^\w -]", "", h.lower()).strip().replace(" ", "-") for h in headings}
                _runtime_require(unquote(url.fragment) in anchors, reason)


class DocumentationPage(HTMLParser):
    """Read the generated page identity and its local browser asset dependencies."""

    def __init__(self):
        super().__init__()
        self.commit = None
        self.assets = []

    def handle_starttag(self, tag, attributes):
        values = dict(attributes)
        if tag == "meta" and values.get("name") == "xa-mass-docs-commit":
            self.commit = values.get("content")
        if tag in {"script", "img", "source"} and values.get("src"):
            self.assets.append(values["src"])
        if tag == "link" and set(values.get("rel", "").split()) & {
                "stylesheet", "modulepreload", "preload", "icon"} and values.get("href"):
            self.assets.append(values["href"])


def documentation_page(content: bytes, path: str) -> tuple[str | None, set[str]]:
    page = DocumentationPage()
    page.feed(content.decode("utf-8"))
    assets = set()
    for reference in page.assets:
        address = urlsplit(reference)
        if address.scheme or address.netloc:
            continue
        target = unquote(urlsplit(urljoin("/" + path, reference)).path).lstrip("/")
        _runtime_require(target.startswith("docs/") and ".." not in PurePosixPath(target).parts,
                         f"Documentation asset escapes /docs/: {path}: {reference}")
        assets.add(target)
    return page.commit, assets


def verify_documentation(files: dict[str, bytes], commit: str) -> None:
    """Check the docs copied into one frontend, without adding another manifest."""
    for name in DOCUMENTATION_PAGES:
        _runtime_require(name in files, "Missing documentation page: " + name)
    for name, content in files.items():
        if not name.startswith("docs/") or not name.endswith(".html"):
            continue
        identity, assets = documentation_page(content, name)
        _runtime_require(identity == commit, "Documentation build identity mismatch: " + name)
        if name in DOCUMENTATION_PAGES:
            _runtime_require(any(asset.endswith(".js") for asset in assets)
                             and any(asset.endswith(".css") for asset in assets),
                             "Documentation page has no script or stylesheet: " + name)
        for asset in assets:
            # VitePress may emit an intentionally empty optional icon stylesheet.
            _runtime_require(asset in files, "Missing documentation asset: " + asset)


def is_application_configuration(name: str) -> bool:
    return re.fullmatch(r"application(?:[-.][^/]*)?\.(?:yaml|yml|properties)", PurePosixPath(name).name) is not None


def verify_server_configuration(server_jar: zipfile.ZipFile) -> None:
    """Both distributions must deliver the same complete host-owned configuration."""
    entries = server_jar.namelist()
    _runtime_require(not any("platform-runtime.yaml" in name for name in entries), "Proof fixture must not be packaged")
    expected = {"BOOT-INF/classes/" + name for name in HOST_CONFIGURATIONS}
    actual = {name for name in entries if not name.startswith("BOOT-INF/lib/") and is_application_configuration(name)}
    _runtime_require(actual == expected, "Server Boot JAR has missing or unexpected application configuration")
    libraries = [name for name in entries if name.startswith("BOOT-INF/lib/xa-mass-") and name.endswith(".jar")]
    _runtime_require(sum(name.startswith("BOOT-INF/lib/xa-mass-server-jvm-") for name in libraries) == 1,
             "Server Boot JAR must contain one platform library")
    for library in libraries:
        with zipfile.ZipFile(io.BytesIO(server_jar.read(library))) as dependency:
            _runtime_require(not any(is_application_configuration(name) for name in dependency.namelist()),
                     "Platform or Scenario dependency contains application configuration: " + library)


def verify_runtime(archive: Path, version: str) -> None:
    root = f"xa-mass-server-runtime-{version}"
    with zipfile.ZipFile(archive) as runtime:
        names = runtime.namelist()
        _runtime_require(names, "runtime archive is empty")
        _runtime_require(not any(is_application_configuration(name) for name in names),
                 "Runtime archive contains unexpected external application configuration")
        _runtime_require(
            len(names) == len(set(names))
            and all(not PurePosixPath(name).is_absolute() and "\\" not in name
                    and ".." not in PurePosixPath(name).parts
                    and bool(PurePosixPath(name).parts)
                    and PurePosixPath(name).parts[0] == root for name in names)
            and all((entry.external_attr >> 16) & 0o170000 != stat.S_IFLNK
                    for entry in runtime.infolist()),
            "runtime archive has unsafe or duplicate entries",
        )
        _runtime_require(
            not any(
                "__pycache__" in PurePosixPath(name).parts
                or name.endswith(".pyc")
                for name in names
            ),
            "runtime archive contains Python build cache",
        )
        allowed_tools = {f"{root}/{entry}" for entry in DEPLOYMENT_TOOLS}
        _runtime_require(
            not any(
                (name.endswith(".py") and name not in allowed_tools and name not in {
                    f"{root}/examples/staging-ingress/{entry}"
                    for entry in STAGING_INGRESS_EXAMPLES if entry.endswith(".py")
                })
                or "wheelhouse" in PurePosixPath(name).parts
                or "python-venv" in PurePosixPath(name).parts
                for name in names
            ),
            "runtime archive contains a Python production artifact",
        )
        required = {
            *(f"{root}/{entry}" for entry in DEPLOYMENT_FILES),
            f"{root}/payload.sha256",
            f"{root}/tools/xa-mass-import.jar",
            f"{root}/lib/xa-mass-server-jvm-{version}.jar",
            f"{root}/frontend/dist/index.html",
            f"{root}/frontend/dist/reference/"
            "platform-diagnostic-codes.json",
            f"{root}/frontend/dist/reference/openapi.json",
            f"{root}/manifest.json",
            f"{root}/THIRD_PARTY_NOTICES.md",
            f"{root}/LICENSE.pure-admin-thin",
        }
        missing = required - set(names)
        _runtime_require(not missing, f"runtime archive is missing: {sorted(missing)}")
        verify_operator_links(runtime, root, set(names))
        for directory, expected in (("batch-checks", BATCH_CHECK_EXAMPLES), ("messages", MESSAGES_EXAMPLES),
                                    ("consumer-business", CONSUMER_BUSINESS_EXAMPLES),
                                    ("xa-llm", LLM_EXAMPLES),
                                    ("staging-ingress", STAGING_INGRESS_EXAMPLES)):
            example_prefix = f"{root}/examples/{directory}/"
            examples = {name.removeprefix(example_prefix) for name in names
                        if name.startswith(example_prefix) and not name.endswith("/")}
            _runtime_require(examples == expected,
                             f"Runtime {directory} examples are missing or contain runtime data")
            for name in expected:
                content = runtime.read(example_prefix + name).decode("utf-8")
                _runtime_require(bool(content.strip()), f"Empty {directory} example: " + name)
                if name.endswith(".json"):
                    _runtime_require(isinstance(json.loads(content), dict), f"{directory} example must be a JSON object: " + name)
        _runtime_require(
            not any(
                name.startswith(f"{root}/scenario-workers/")
                for name in names
            ),
            "runtime archive contains the repository-local Worker Simulator",
        )
        _runtime_require(
            not any(name.startswith(f"{root}/config/") for name in names),
            "runtime archive retains a Java Pacer config directory",
        )

        manifest = json.loads(runtime.read(f"{root}/manifest.json"))
        _runtime_require(manifest.get("schemaVersion") == 6, "manifest schema mismatch")
        _runtime_require(manifest.get("version") == version, "manifest version mismatch")
        _runtime_require(
            re.fullmatch(r"[0-9a-f]{40}", manifest.get("gitCommit", ""))
            is not None,
            "manifest gitCommit is not full SHA",
        )
        _runtime_require(
            manifest.get("serverJar")
            == f"lib/xa-mass-server-jvm-{version}.jar",
            "manifest Server JAR mismatch",
        )
        _runtime_require(manifest.get("javaVersion") == 21, "Java version mismatch")
        _runtime_require(
            "kernelWheel" not in manifest and "pythonRequires" not in manifest,
            "manifest retains Python production fields",
        )
        _runtime_require(
            manifest.get("defaultSpringProfile") == "default",
            "Default Spring Profile mismatch",
        )
        _runtime_require(
            manifest.get("springProfiles")
            == ["default", "consumer", "preview"],
            "Spring Profiles mismatch",
        )
        _runtime_require(manifest.get("frontendIncluded") is True, "Frontend mismatch")
        frontend_prefix = f"{root}/frontend/dist/"
        verify_documentation({
            name.removeprefix(frontend_prefix): runtime.read(name)
            for name in names if name.startswith(frontend_prefix) and not name.endswith("/")
        }, manifest["gitCommit"])
        _runtime_require(
            "workerSimulatorHost" not in manifest,
            "manifest retains the repository-local Worker Simulator",
        )

        diagnostic_codes = json.loads(
            runtime.read(
                f"{root}/frontend/dist/reference/"
                "platform-diagnostic-codes.json"
            )
        )
        _runtime_require(
            diagnostic_codes.get("schemaVersion") == 1,
            "diagnostic dictionary schema mismatch",
        )
        _runtime_require(
            diagnostic_codes.get("version") == manifest.get("version"),
            "diagnostic dictionary version mismatch",
        )
        _runtime_require(
            diagnostic_codes.get("gitCommit") == manifest.get("gitCommit"),
            "diagnostic dictionary gitCommit mismatch",
        )
        diagnostic_owners = diagnostic_codes.get("owners")
        _runtime_require(
            isinstance(diagnostic_owners, list),
            "diagnostic dictionary owners are invalid",
        )
        _runtime_require(
            all(isinstance(owner, dict) for owner in diagnostic_owners),
            "diagnostic dictionary owner entry is invalid",
        )
        _runtime_require(
            [owner.get("owner") for owner in diagnostic_owners]
            == [
                "server_jvm",
                "transport:netty-adapter",
                "transport:worker-core",
            ],
            "diagnostic dictionary owner allowlist mismatch",
        )
        diagnostic_owner_coordinates = " ".join(
            str(owner.get(field, ""))
            for owner in diagnostic_owners
            for field in ("owner", "module", "definition")
        ).lower()
        _runtime_require(
            all(
                excluded not in diagnostic_owner_coordinates
                for excluded in (
                    "scenario",
                    "integration",
                    "capability",
                    "android",
                    "frontend",
                    "distribution",
                )
            ),
            "diagnostic dictionary contains a non-Platform owner",
        )

        openapi = json.loads(
            runtime.read(f"{root}/frontend/dist/reference/openapi.json")
        )
        _runtime_require(openapi.get("openapi") == "3.1.0", "OpenAPI version mismatch")
        if "/api/v1/llm/members" in openapi.get("paths", {}):
            site = f"{root}/frontend/dist/llm/index.html"
            _runtime_require(site in names and b"XA LLM" in runtime.read(site)
                             and runtime.read(site) != runtime.read(f"{root}/frontend/dist/index.html"),
                             "Missing separate XA LLM site")
        _runtime_require(
            "servers" not in openapi,
            "OpenAPI snapshot contains a runtime URL",
        )
        _runtime_require(
            openapi.get("info", {}).get("title") == "XA Mass Runtime API",
            "OpenAPI title mismatch",
        )
        openapi_paths = openapi.get("paths")
        _runtime_require(
            isinstance(openapi_paths, dict) and bool(openapi_paths),
            "OpenAPI paths are invalid",
        )
        _runtime_require(
            all(path.startswith("/api/v1/") for path in openapi_paths),
            "OpenAPI snapshot contains a non-public path",
        )
        _runtime_require(
            [tag.get("name") for tag in openapi.get("tags", [])]
            == [
                "Development Users",
                "Worker Resources",
                "Tasks",
                "Runtime View",
                "Worker Delivery",
            ],
            "OpenAPI tag order mismatch",
        )

        with zipfile.ZipFile(io.BytesIO(runtime.read(f"{root}/tools/xa-mass-import.jar"))) as importer:
            _runtime_require(any(name.startswith("BOOT-INF/lib/sqlite-jdbc-") for name in importer.namelist()),
                             "The offline importer requires the legacy SQLite reader")
        server_jar_name = f"{root}/lib/xa-mass-server-jvm-{version}.jar"
        server_jar_path = archive.parent / f".{archive.name}.server-jar.tmp"
        try:
            server_jar_path.write_bytes(runtime.read(server_jar_name))
            with zipfile.ZipFile(server_jar_path) as server_jar:
                verify_server_configuration(server_jar)
                server_entries = server_jar.namelist()
                _runtime_require(not any("sqlite-jdbc" in name or name.endswith("/LegacyImport.class")
                                         for name in server_entries), "Runtime must exclude legacy persistence")
                for driver in ("postgresql-", "flyway-core-", "flyway-database-postgresql-", "HikariCP-"):
                    _runtime_require(any(name.startswith("BOOT-INF/lib/" + driver) for name in server_entries),
                                     "Missing PostgreSQL dependency " + driver)
                _runtime_require(
                    not any(name.startswith("BOOT-INF/classes/sms-frontend/")
                            for name in server_entries),
                    "Server Boot JAR contains retired independent SMS frontend assets",
                )
                _runtime_require(
                    not any(
                        name.startswith(
                            "BOOT-INF/lib/xa-mass-worker-simulator"
                        )
                        or name.startswith("BOOT-INF/lib/libphonenumber-")
                        or name.startswith("BOOT-INF/lib/carrier-")
                        for name in server_entries
                    ),
                    "Server Boot JAR contains Worker Simulator implementation",
                )
        finally:
            server_jar_path.unlink(missing_ok=True)

        _runtime_require(runtime.getinfo(f"{root}/xa-mass").external_attr >> 16 & 0o111,
                         "Missing executable deployment entrypoint")
        index = f"{root}/payload.sha256"
        expected = runtime.read(index).decode().splitlines()
        actual = []
        for entry in runtime.infolist():
            if not entry.is_dir() and entry.filename != index:
                with runtime.open(entry) as stream:
                    h = hashlib.sha256()
                    for part in iter(lambda: stream.read(1024*1024), b""):
                        h.update(part)
                actual.append(h.hexdigest() + "  " + entry.filename.removeprefix(root + "/"))
        _runtime_require(sorted(expected) == sorted(actual), "Deployment payload index mismatch")


SDK_V1_ARTIFACTS = {
    "xa-mass-worker-delivery-contract": "jar",
    "xa-mass-worker-core": "jar",
    "xa-mass-android-worker": "aar",
    "xa-mass-android-capability-http": "aar",
}


SDK_V2_ARTIFACTS = {
    **SDK_V1_ARTIFACTS,
    "xa-mass-java-worker": "jar",
    "xa-mass-runtime-client": "jar",
}
SDK_SCHEMAS = {1: SDK_V1_ARTIFACTS, 2: SDK_V2_ARTIFACTS}
SDK_EXAMPLE_FILES = {
    "README.md", "run.py", "settings.gradle", "build.gradle", "caller/build.gradle", "worker/build.gradle",
    "gradlew", "gradlew.bat", "gradle/wrapper/gradle-wrapper.jar", "gradle/wrapper/gradle-wrapper.properties",
    "caller/src/main/java/nightly/RuntimeCaller.java", "worker/src/main/java/nightly/NightlyWorker.java",
}
PROVIDER_GATEWAY_FILES = {f"staging_ingress/{name}" for name in ("__init__.py", "gateway.py", "renderer.py")}
MIXED_PROVIDER_FILES = {"android_supply.py"} | {
    f"caller/src/main/java/nightly/{name}.java"
    for name in ("RegistrationSetup", "RegistrationTasks", "RegistrationAcceptance")
}


def _sdk_require(condition: bool, message: str) -> None:
    if not condition:
        raise RuntimeError(message)


def _safe_members(archive: zipfile.ZipFile, expected_root: str, label: str = "Worker SDK") -> set[str]:
    names: set[str] = set()
    for entry in archive.infolist():
        path = PurePosixPath(entry.filename)
        _sdk_require(
            not path.is_absolute()
            and bool(path.parts)
            and ".." not in path.parts,
            f"unsafe {label} ZIP entry: {entry.filename}",
        )
        _sdk_require(
            path.parts[0] == expected_root,
            f"{label} ZIP has an unexpected root",
        )
        _sdk_require(entry.filename not in names, f"{label} ZIP has duplicates")
        file_type = (entry.external_attr >> 16) & 0o170000
        _sdk_require(file_type != stat.S_IFLNK, f"{label} ZIP contains a symlink")
        names.add(entry.filename)
    return names


def _pom_dependencies(payload: bytes, sdk_version: str | None) -> set[tuple[str, str]]:
    root = ElementTree.fromstring(payload)
    namespace = ""
    if root.tag.startswith("{"):
        namespace = root.tag.partition("}")[0] + "}"
    dependencies: set[tuple[str, str]] = set()
    for dependency in root.findall(
        f"{namespace}dependencies/{namespace}dependency"
    ):
        group = dependency.findtext(f"{namespace}groupId")
        artifact = dependency.findtext(f"{namespace}artifactId")
        if sdk_version is not None and group == "com.xa.mass":
            _sdk_require(dependency.findtext(f"{namespace}version") == sdk_version,
                         f"SDK POM references a different version of {artifact}")
        if sdk_version is not None and dependency.findtext(f"{namespace}scope", "compile") not in {"compile", "runtime"}:
            continue
        if group and artifact:
            dependencies.add((group, artifact))
    return dependencies


def verify_sdk(archive_path: Path, version: str, *, expected_schema: int | None = None) -> None:
    root = f"xa-mass-worker-sdk-{version}"
    with zipfile.ZipFile(archive_path) as archive:
        names = _safe_members(archive, root)
        for relative in ("manifest.json", "LICENSE", "THIRD_PARTY_NOTICES.md"):
            _sdk_require(f"{root}/{relative}" in names, f"missing {relative}")
        manifest = json.loads(archive.read(f"{root}/manifest.json"))
        schema = manifest.get("schemaVersion")
        _sdk_require(type(schema) is int and schema in SDK_SCHEMAS
                     and (expected_schema is None or schema == expected_schema), "SDK manifest schema mismatch")
        artifacts = SDK_SCHEMAS[schema]
        _sdk_require(manifest.get("version") == version, "SDK manifest version mismatch")
        _sdk_require(
            re.fullmatch(r"[0-9a-f]{40}", manifest.get("gitCommit", ""))
            is not None,
            "SDK manifest commit is invalid",
        )
        _sdk_require(manifest.get("repository") == "repository", "repository mismatch")
        expected_manifest = [
            {
                "groupId": "com.xa.mass",
                "artifactId": artifact,
                "packaging": packaging,
            }
            for artifact, packaging in artifacts.items()
        ]
        _sdk_require(
            manifest.get("artifacts") == expected_manifest,
            "SDK manifest artifacts differ",
        )

        if schema == 2:
            prefix = f"{root}/examples/independent-runtime/"
            files = {name.removeprefix(prefix) for name in names if name.startswith(prefix) and not name.endswith("/")}
            expected_example = SDK_EXAMPLE_FILES
            if files & PROVIDER_GATEWAY_FILES or tuple(map(int, version.split("."))) >= (4, 16, 0):
                expected_example = expected_example | PROVIDER_GATEWAY_FILES
            if files & MIXED_PROVIDER_FILES or tuple(map(int, version.split("."))) >= (4, 17, 0):
                expected_example = expected_example | MIXED_PROVIDER_FILES
            if "test_postgres.py" in files:
                expected_example = expected_example | {"test_postgres.py"}
            _sdk_require(expected_example <= files, "SDK is missing independent Runtime example files")
            for name in files - expected_example:
                _sdk_require(name.startswith(("caller/src/main/java/", "worker/src/main/java/")) and name.endswith(".java"),
                             f"Unexpected independent Runtime example file: {name}")

        pom_dependencies: dict[str, set[tuple[str, str]]] = {}
        for artifact, packaging in artifacts.items():
            base = f"{root}/repository/com/xa/mass/{artifact}/{version}/{artifact}-{version}"
            required = {
                f"{base}.{packaging}",
                f"{base}.pom",
                f"{base}-sources.jar",
            }
            _sdk_require(not (required - names), f"{artifact} publication is incomplete")
            pom_dependencies[artifact] = _pom_dependencies(
                archive.read(f"{base}.pom"), version if schema == 2 else None
            )

        _sdk_require(
            ("com.google.code.gson", "gson")
            in pom_dependencies["xa-mass-worker-delivery-contract"],
            "Delivery contract POM lost Gson",
        )
        _sdk_require(
            ("com.xa.mass", "xa-mass-worker-delivery-contract")
            in pom_dependencies["xa-mass-worker-core"],
            "Worker Core POM lost the Delivery contract",
        )
        _sdk_require(
            ("com.xa.mass", "xa-mass-worker-core")
            in pom_dependencies["xa-mass-android-worker"],
            "Android Worker POM lost Worker Core",
        )
        _sdk_require(
            ("com.squareup.okhttp3", "okhttp")
            in pom_dependencies["xa-mass-android-worker"],
            "Android Worker POM lost OkHttp",
        )
        _sdk_require(
            ("com.xa.mass", "xa-mass-worker-core")
            in pom_dependencies["xa-mass-android-capability-http"],
            "Capability HTTP POM lost Worker Core",
        )
        _sdk_require(
            ("org.nanohttpd", "nanohttpd")
            in pom_dependencies["xa-mass-android-capability-http"],
            "Capability HTTP POM lost NanoHTTPD",
        )

        if schema == 2:
            _sdk_require(("com.xa.mass", "xa-mass-worker-core") in pom_dependencies["xa-mass-java-worker"]
                         and ("com.squareup.okhttp3", "okhttp") in pom_dependencies["xa-mass-java-worker"],
                         "Java Worker POM lost Worker Core or OkHttp")
            _sdk_require(("com.google.code.gson", "gson") in pom_dependencies["xa-mass-runtime-client"],
                         "Runtime client POM lost Gson")


def consume_sdk(
    archive_path: Path, version: str, consumer_project: Path
) -> None:
    spec = importlib.util.spec_from_file_location("xa_android_consumer", consumer_project / "run_consumer.py")
    consumer = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(consumer)
    with zipfile.ZipFile(archive_path) as source:
        commit = json.loads(source.read(f"xa-mass-worker-sdk-{version}/manifest.json"))["gitCommit"]
    with tempfile.TemporaryDirectory(prefix="xa-mass-worker-sdk-proof-") as temporary:
        root = Path(temporary).resolve()
        sdk = consumer.prepare_sdk(archive_path, version, commit, consumer.digest(archive_path), root / "installation")
        project = root / "consumer"
        consumer.copy_consumer(project)
        wrapper = project / ("gradlew.bat" if os.name == "nt" else "gradlew")
        command = [str(wrapper), "--no-daemon", "-p", str(project),
                   f"-PxaMassSdkRoot={sdk}", f"-PxaMassVersion={version}", f"-PxaMassCommit={commit}",
                   ":worker-demo:assembleDebug", ":worker-demo:assembleLab1",
                   ":worker-demo:assembleLab2", ":worker-demo:assembleLab3"]
        if os.name == "nt":
            command = ["cmd.exe", "/d", "/c", *command]
        subprocess.run(command, check=True)


SIMULATOR_FILES = ("manifest.json", "LICENSE", "THIRD_PARTY_NOTICES.md", "README.md",
                   "bin/xa-mass-worker-simulator", "bin/xa-mass-worker-simulator.bat",
                   "acceptance/finite_round.py", "acceptance/run_loaded.py",
                   "acceptance/support/__init__.py", "acceptance/support/processes.py", "acceptance/support/process_sampling.py",
                   "acceptance/support/scenario_inventory.py",
                   "acceptance/performance/run_worker_call_performance.py", "acceptance/performance/lane_trend.py",
                   "acceptance/performance/diagnostics.jfc", "acceptance/performance/lane-attribution.jfc",
                   "examples/remote-host.json")


def verify_simulator(archive_path: Path, version: str) -> None:
    """The published external-user kit and its existing compiled consumers, without private state."""
    root = f"xa-mass-worker-simulator-{version}"
    with zipfile.ZipFile(archive_path) as archive:
        names = _safe_members(archive, root, "Worker Simulator kit")
        relative = {name[len(root) + 1:] for name in names if not name.endswith("/")}
        missing = [name for name in SIMULATOR_FILES if name not in relative]
        _sdk_require(not missing, "Worker Simulator kit is missing " + ", ".join(missing))
        manifest = json.loads(archive.read(f"{root}/manifest.json"))
        _sdk_require(manifest == {
            "schemaVersion": 3, "version": version, "gitCommit": manifest.get("gitCommit"), "javaVersion": 21,
            "simulatorEntry": "bin/xa-mass-worker-simulator", "roundEntry": "acceptance/finite_round.py",
            "loadedEntry": "acceptance/run_loaded.py",
            "performanceEntry": "acceptance/performance/run_worker_call_performance.py",
        } and re.fullmatch(r"[0-9a-f]{40}", str(manifest.get("gitCommit"))) is not None,
            "Worker Simulator kit manifest differs from the current contract")
        # Validate the shipped entry's dependency, not the verifier checkout's version.
        # Self-contained immutable kits do not import the newer report module.
        entry_source = archive.read(f"{root}/{manifest['performanceEntry']}").decode("utf-8-sig")
        try:
            imports = ast.walk(ast.parse(entry_source))
            requires_reporting = any(
                isinstance(node, ast.ImportFrom) and node.level == 0 and node.module == "reporting"
                or isinstance(node, ast.Import) and any(alias.name == "reporting" for alias in node.names)
                for node in imports
            )
        except SyntaxError as failure:
            raise RuntimeError("Worker Simulator Performance entry is invalid Python") from failure
        if requires_reporting:
            reporter = "acceptance/performance/reporting.py"
            _sdk_require(reporter in relative and archive.getinfo(f"{root}/{reporter}").file_size > 0,
                         "Worker Simulator Performance entry is missing its reporting.py dependency")
        for jar in ("xa-mass-worker-simulator-jvm", "xa-mass-worker-core", "xa-mass-java-worker",
                    "xa-mass-worker-delivery-contract"):
            _sdk_require(f"lib/{jar}-{version}.jar" in relative, f"Worker Simulator kit lacks {jar} {version}")
        for jar in ("xa-mass-worker-loaded-recovery", "xa-mass-worker-delivery-contract"):
            _sdk_require(f"acceptance/loaded/lib/{jar}-{version}.jar" in relative,
                         f"Worker Simulator kit lacks loaded consumer {jar} {version}")
        for jar in ("xa-mass-worker-call-performance", "xa-mass-worker-delivery-contract"):
            _sdk_require(f"acceptance/performance/harness/lib/{jar}-{version}.jar" in relative,
                         f"Worker Simulator kit lacks Performance consumer {jar} {version}")
        entry = archive.getinfo(f"{root}/bin/xa-mass-worker-simulator")
        _sdk_require((entry.external_attr >> 16) & 0o111, "Worker Simulator entry is not executable")
        private = [name for name in relative
                   if PurePosixPath(name).parts[0] in ("data", "private")
                   or name.endswith(".jsonl") or "credential" in name.lower()
                   or PurePosixPath(name).name in ("worker-access.json", "access-key.txt")]
        _sdk_require(not private, "Worker Simulator kit contains inventory or private files")
        template = json.loads(archive.read(f"{root}/examples/remote-host.json"))
        _sdk_require(isinstance(template, dict) and "secret" not in json.dumps(template).lower(),
                     "Worker Simulator Host template must reference, not contain, a credential")


def verify_preview(archive, frontend):
    root = "xa-mass-scenario-preview-0.1.0-preview"
    with zipfile.ZipFile(archive) as bundle:
        names = bundle.namelist()
        if not names or len(names) != len(set(names)) or any("\\" in name or ".." in PurePosixPath(name).parts
                or PurePosixPath(name).parts[0] != root for name in names):
            raise ValueError("Unsafe or duplicate archive member")
        files = {name[len(root) + 1:]: bundle.read(name) for name in names if not name.endswith("/")}
        if any(is_application_configuration(name) and name != "config/application-preview.yaml" for name in files):
            raise ValueError("Preview contains unexpected external application configuration")
        required = {"run_preview.py", "local_runtime.py", "chat_upstream.py", "requirements.txt", "README.md", "preview-manifest.json", "config/application-preview.yaml"}
        required.update(PROVIDER_GATEWAY_FILES | {"preview_supplier.py"})
        required.update("worker-simulator/config/" + name + ".json" for name in ("lab", "messages", "products"))
        if not required <= files.keys():
            raise ValueError("Incomplete Preview entrypoints")
        manifest = json.loads(files["preview-manifest.json"])
        if manifest["scenarios"] != ["messages", "batch-checks", "chat"] or manifest["processModel"] != ["server", "host", "chat-upstream", "chat-host"]:
            raise ValueError("Wrong default composition")
        if len(manifest["gitCommit"]) != 40:
            raise ValueError("Missing build identity")
        for name, fingerprint in manifest["sha256"].items():
            if hashlib.sha256(files[name]).hexdigest() != fingerprint:
                raise ValueError("Artifact fingerprint mismatch: " + name)
        prefix = "frontend/dist/"
        expected = {path.relative_to(frontend).as_posix(): path.read_bytes() for path in frontend.rglob("*") if path.is_file()}
        actual = {name[len(prefix):]: data for name, data in files.items() if name.startswith(prefix)}
        verify_documentation(actual, manifest["gitCommit"])
        dictionary = "reference/platform-diagnostic-codes.json"
        if dictionary not in actual or json.loads(actual[dictionary])["gitCommit"] != manifest["gitCommit"]:
            raise ValueError("Missing current-build diagnostic dictionary")
        expected.pop(dictionary, None)
        actual.pop(dictionary)
        if "index.html" not in expected or actual != expected:
            raise ValueError("Preview does not contain the current unified frontend")
        if not actual.get("llm/index.html") or actual["llm/index.html"] == actual["index.html"]:
            raise ValueError("Preview requires the independent XA LLM entry")
        for component in ("MessagePage-", "LlmWorkspace-"):
            if not any(name.startswith("static/js/" + component) for name in actual):
                raise ValueError("Missing lazy product page")
        jars = [name for name in files if name.startswith("lib/") and name.endswith(".jar")]
        if len(jars) != 1:
            raise ValueError("Expected one Server JAR")
        if not any(name.startswith("worker-simulator/lib/xa-mass-worker-simulator-") for name in files):
            raise ValueError("Missing actual Worker Simulator")
        chat_inputs = {name for name in files if name.startswith("chat-worker/")} | {"chat_upstream.py"}
        if chat_inputs != {"chat-worker/llm-worker.jar", "chat-worker/worker.example.json", "chat_upstream.py"} or not chat_inputs <= manifest["sha256"].keys():
            raise ValueError("Unexpected or unverified Chat Worker input")
        sample = json.loads(files["chat-worker/worker.example.json"])
        if (set(sample) != {"hostKey", "runtimeApiBaseUrl", "statusFile", "providers"}
                or set(sample["providers"]) != {"provider-a", "provider-b"}
                or any(set(p) != {"models", "endpoint", "maxParallel", "awaitHealth"}
                       or not isinstance(p["models"], list) or len(p["models"]) != 1
                       or not isinstance(p["models"][0], str) or not p["models"][0]
                       or p["awaitHealth"] is not True for p in sample["providers"].values())):
            raise ValueError("Expected a credential-free reference Host example")
        with zipfile.ZipFile(io.BytesIO(files["chat-worker/llm-worker.jar"])) as worker:
            main = "com.xa.mass.worker.javase.ChatWorkerHost"
            if (not {main.replace(".", "/") + ".class", "com/xa/mass/worker/javase/ChatWorker.class",
                     "okhttp3/OkHttpClient.class"} <= set(worker.namelist()) or
                    ("Main-Class: " + main) not in worker.read("META-INF/MANIFEST.MF").decode().splitlines()):
                raise ValueError("Missing executable Chat Worker, dependencies or deployed entrypoint")
        if any({"node_modules", "private", "chat-private"} & set(PurePosixPath(name).parts)
                or "data/batch-checks/" in name
                or name.endswith((".jsonl", "package.json", "gradlew", "build.gradle", ".log", ".mv.db", ".trace.db", ".lock", ".tmp")) for name in files):
            raise ValueError("Source toolchain or private run material in Preview")
        with zipfile.ZipFile(io.BytesIO(files[jars[0]])) as jar:
            verify_server_configuration(jar)
            if jar.read("BOOT-INF/classes/application-preview.yaml") != files["config/application-preview.yaml"]:
                raise ValueError("External preview configuration differs from the packaged host configuration")
            entries = jar.namelist()
            if any("sms-frontend/" in name or "worker-simulator" in name or "sms-reception" in name for name in entries):
                raise ValueError("Server embeds a separate frontend or Worker Simulator")
            if not any(re.fullmatch(r"BOOT-INF/lib/xa-mass-chat-.+\.jar", name) for name in entries):
                raise ValueError("Chat backend absent")
            if not any("xa-mass-message-campaigns-" in name for name in entries):
                raise ValueError("Messages backend absent")
            if not any("xa-mass-batch-checks-" in name for name in entries):
                raise ValueError("Batch checks backend absent")
            if any(name.startswith("BOOT-INF/lib/h2-") and name.endswith(".jar") for name in entries):
                raise ValueError("Retired H2 runtime dependency in Preview")
            scenario = next(name for name in entries if "xa-mass-batch-checks-" in name)
            with zipfile.ZipFile(io.BytesIO(jar.read(scenario))) as module:
                if "batch-checks/preview-configuration.json" not in module.namelist():
                    raise ValueError("Batch Checks configuration seed absent")
        if set(name for name in files if name.startswith("worker-simulator/config/")) != {
                name for name in required if name.startswith("worker-simulator/config/")}:
            raise ValueError("Unexpected Preview Simulator configuration")
        if any(PurePosixPath(name).name.startswith("SmsPage-") for name in files):
            raise ValueError("Preview contains retired SMS page")
    return {"passed": True, "archiveSha256": hashlib.sha256(archive.read_bytes()).hexdigest(),
            "fingerprintedFiles": len(manifest["sha256"]), "unifiedFrontendFiles": len(actual),
            "gitCommit": manifest["gitCommit"], "scenarios": manifest["scenarios"]}


def main(arguments: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    actions = parser.add_subparsers(dest="component", required=True)
    for component in ("runtime", "sdk", "simulator", "preview"):
        action = actions.add_parser(component)
        action.add_argument("--archive", type=Path, required=True)
        if component == "preview":
            action.add_argument("--frontend", type=Path, required=True)
            action.add_argument("--output", type=Path)
        else:
            action.add_argument("--version", required=True)
        if component == "sdk":
            action.add_argument("--consumer-project", type=Path)
    args = parser.parse_args(arguments)
    archive = args.archive.resolve()
    if args.component == "runtime":
        verify_runtime(archive, args.version)
        print(f"Runtime archive verified: {archive}")
    elif args.component == "sdk":
        verify_sdk(archive, args.version)
        if args.consumer_project is not None:
            consume_sdk(archive, args.version, args.consumer_project.resolve())
        print(f"Worker SDK distribution proof succeeded: {archive}")
    elif args.component == "simulator":
        verify_simulator(archive, args.version)
        print(f"Worker Simulator kit verified: {archive}")
    else:
        result = json.dumps(verify_preview(archive, args.frontend), indent=2)
        if args.output:
            args.output.parent.mkdir(parents=True, exist_ok=True)
            args.output.write_text(result, encoding="utf-8")
        print(result)
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
