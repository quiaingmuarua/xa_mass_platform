"""Build Release-pinned Android consumers and operate their private Emulator sandboxes."""

import hashlib
import importlib.util
import json
import os
from pathlib import Path
import re
import shutil
import subprocess
import sys
import time
from urllib.parse import urlsplit
import zipfile


LABS = ("lab1", "lab2", "lab3")
PACKAGE = "com.xa.mass.integration.androidworker."
ACTIVITY = "/com.xa.mass.android.workerdemo.MainActivity"


class AndroidFailure(Exception):
    """Fixed proof diagnostic safe to publish."""


def check(value, message):
    if not value:
        raise AndroidFailure(message)


def pinned_app(source, commit, work, env=None):
    source = source.resolve()
    args = ["git", "-C", str(source)]
    head = subprocess.check_output([*args, "rev-parse", "HEAD"], text=True, env=env).strip()
    prefix = subprocess.check_output([*args, "rev-parse", "--show-prefix"], text=True, env=env).strip()
    check(head == commit and prefix == "xa-android/", "Android source checkout differs from the expected SDK commit")
    archive = work / "android-source.zip"
    subprocess.run(["git", "-C", str(source.parent), "archive", "--format=zip", "--output", str(archive), commit + ":xa-android"],
                   check=True, timeout=60, env=env)
    app = work / "android-source"
    with zipfile.ZipFile(archive) as tree:
        tree.extractall(app)
    return app


class AndroidSupply:
    def __init__(self, args, work, origin, ca, registration, env):
        self.serial = args.android_serial
        self.work = work
        self.origin = origin
        self.ca = ca
        self.registration = registration
        self.env = env.copy()
        for key in ("ANDROID_HOME", "ANDROID_SDK_ROOT", "ANDROID_USER_HOME", "ANDROID_ADB_SERVER_PORT",
                    "ADB_SERVER_SOCKET", "MAVEN_CENTRAL_MIRROR_URL"):
            if key in os.environ:
                self.env[key] = os.environ[key]
        self.adb_bin = shutil.which("adb", path=self.env["PATH"])
        check(self.adb_bin and re.fullmatch(r"emulator-[0-9]+", self.serial), "An explicitly selected Emulator is required")
        self.app = pinned_app(args.android_source, args.commit, work, self.env)
        spec = importlib.util.spec_from_file_location("pinned_emulator_freezer", self.app / "emulator_freezer.py")
        device = importlib.util.module_from_spec(spec)
        spec.loader.exec_module(device)
        self.freezer = device.EmulatorFreezer(self.adb_text)
        self.apks = {}
        self.installed = []
        self.reverse = None

    def adb(self, *args, must_succeed=True, timeout=30):
        result = subprocess.run([self.adb_bin, "-s", self.serial, *args], capture_output=True,
                                timeout=timeout, env=self.env)
        if must_succeed:
            check(result.returncode == 0, "Selected Emulator operation failed: " + args[0])
        return result

    def adb_text(self, *args, timeout=30):
        return self.adb(*args, timeout=timeout).stdout.decode("utf-8", "replace").strip()

    def has_package(self, package):
        return "package:" + package in self.adb_text("shell", "pm", "list", "packages", package).splitlines()

    def build(self, args, sdk):
        spec = importlib.util.spec_from_file_location("pinned_android_consumer", self.app / "run_consumer.py")
        consumer = importlib.util.module_from_spec(spec)
        spec.loader.exec_module(consumer)
        # The Android Owner verifies the archive and publishes its project-local SDK origin receipt.
        verified = consumer.prepare_sdk(args.sdk_zip, args.version, args.commit, args.sdk_sha256, sdk.parent)
        check(verified == sdk, "Android build resolved another SDK installation")
        command = ["sh", "gradlew", "--no-daemon", "--console=plain", f"-PxaMassSdkRoot={sdk}",
                   f"-PxaMassVersion={args.version}", f"-PxaMassCommit={args.commit}",
                   f"-PxaMassRuntimeApiBaseUrl={self.origin}", "-PxaMassGatewayCredentialRequired=true"]
        if self.ca:
            command.append(f"-PxaMassTestCaFile={self.ca}")
        command.extend(":worker-demo:assemble" + lab.capitalize() for lab in LABS)
        with (self.work / "logs/android-build.log").open("wb") as log:
            build = subprocess.run(command, cwd=self.app, env=self.env, stdout=log,
                                   stderr=subprocess.STDOUT, timeout=900)
        check(build.returncode == 0, "Android consumer build failed")
        resolved = json.loads((self.app / "build/sdk-consumption.json").read_text(encoding="utf-8"))
        check(resolved["sdkArchiveSha256"] == args.sdk_sha256 and resolved["gitCommit"] == args.commit
              and resolved["runtimeApiBaseUrl"] == self.origin, "Android build provenance mismatch")
        hashes = {}
        for lab in LABS:
            apk = self.app / f"worker-demo/build/outputs/apk/{lab}/xa-mass-android-worker-demo-{lab}.apk"
            self.apks[lab] = apk
            hashes[lab] = hashlib.sha256(apk.read_bytes()).hexdigest()
        return {"appCommit": args.commit, "sdkSha256": args.sdk_sha256, "apkSha256": hashes, "workerOrigin": self.origin}

    def open(self, provider_key, provider, group):
        check(self.adb("shell", "getprop", "ro.kernel.qemu").stdout.strip() == b"1"
              and self.adb("shell", "getprop", "ro.build.version.sdk").stdout.strip() == b"33",
              "Expected an API 33 Emulator")
        for lab in LABS:
            check(not self.has_package(PACKAGE + lab), "Selected Emulator already contains a target Lab App")
        self.freezer.disable_freezer()
        if self.ca:
            port = "tcp:" + str(urlsplit(self.origin).port)
            self.adb("reverse", "--no-rebind", port, port)
            self.reverse = port
        credential = self.work / "android-access.json"
        with open(credential, "x", encoding="utf-8", opener=lambda p, flags: os.open(p, flags, 0o600)) as stream:
            json.dump({"allowedOrigin": self.origin, "providerAccessKey": provider_key.read_text().strip(),
                       "providerUserId": provider, "workerGroupId": group}, stream)
        for lab, apk in self.apks.items():
            package = PACKAGE + lab
            self.installed.append(package)
            self.adb("install", str(apk), timeout=120)
            self.adb("shell", "am", "force-stop", package)
            with (self.work / "logs/android-provision.log").open("ab") as log:
                proc = subprocess.run([sys.executable, str(self.app / "provision_worker_access.py"),
                                       "--device", self.serial, "--package", package,
                                       "--credential-file", str(credential)], env=self.env, stdout=log,
                                      stderr=subprocess.STDOUT, timeout=100)
            check(proc.returncode == 0, "Provider credential provisioning failed")
            self.start(lab)
        credential.unlink()
        self.registration.mkdir(exist_ok=True)
        for lab in LABS:
            self.read_ready(lab)

    def start(self, lab):
        self.adb("shell", "am", "start", "-W", "-n", PACKAGE + lab + ACTIVITY, timeout=60)

    def stop_restricted(self):
        self.adb("shell", "am", "force-stop", PACKAGE + "lab2")
        process = self.adb("shell", "pidof", PACKAGE + "lab2", must_succeed=False)
        check(process.returncode == 1 and not process.stdout.strip(), "Restricted App still has a process")
        self.adb("shell", "run-as", PACKAGE + "lab2", "rm", "no_backup/provider-ready.json")

    def read_ready(self, lab):
        deadline = time.monotonic() + 90
        while time.monotonic() < deadline:
            proc = self.adb("shell", "-T", "run-as", PACKAGE + lab, "cat", "no_backup/provider-ready.json",
                            must_succeed=False)
            if proc.returncode == 0:
                try:
                    record = json.loads(proc.stdout)
                except (UnicodeError, ValueError):
                    record = None
                if isinstance(record, dict) and isinstance(record.get("workerId"), str):
                    (self.registration / (lab + "-ready.json")).write_bytes(proc.stdout)
                    return
            time.sleep(0.3)
        raise AndroidFailure("Android ready receipt timed out: " + lab)

    def collect_receipts(self):
        for lab in LABS:
            data = self.adb("shell", "-T", "run-as", PACKAGE + lab, "cat", "no_backup/provider-receipts.jsonl").stdout
            (self.registration / (lab + "-receipts.jsonl")).write_bytes(data)

    def close(self):
        errors = []
        for package in reversed(self.installed):
            try:
                if self.has_package(package):
                    self.adb("uninstall", package, timeout=60)
                    check(not self.has_package(package), "Provider Lab App remains installed")
            except (AndroidFailure, OSError, subprocess.SubprocessError):
                errors.append(package)
        if self.reverse:
            try:
                self.adb("reverse", "--remove", self.reverse)
            except (AndroidFailure, OSError, subprocess.SubprocessError):
                errors.append("reverse")
        try:
            self.freezer.restore_freezer()
        except (RuntimeError, AndroidFailure, OSError, subprocess.SubprocessError):
            errors.append("freezer")
        check(not errors, "Android cleanup did not finish")
