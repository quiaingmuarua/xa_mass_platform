"""Keep concurrent Lab Apps runnable on a temporary API 33 Emulator."""

import re
import time


class EmulatorFreezer:
    def __init__(self, adb):
        self.adb = adb
        self.freezer_original = None

    def wait_boot(self) -> None:
        self.adb("wait-for-device", timeout=180)
        deadline = time.monotonic() + 180
        while time.monotonic() < deadline:
            if self.adb("shell", "getprop", "sys.boot_completed") == "1":
                return
            time.sleep(1)
        raise TimeoutError("Selected Emulator did not finish booting")

    def reboot(self) -> None:
        # An orderly framework shutdown persists SettingsProvider's asynchronous writes.
        self.adb("shell", "svc", "power", "reboot")
        self.adb("wait-for-disconnect", timeout=60)
        self.wait_boot()

    def freezer_enabled(self) -> bool:
        settings = self.adb("shell", "dumpsys", "activity", "settings")
        value = re.search(r"^\s*use_freezer=(true|false)\s*$", settings, re.MULTILINE)
        if value is None:
            raise RuntimeError("Cannot establish Emulator cached-app freezer state")
        return value.group(1) == "true"

    def disable_freezer(self) -> None:
        if not self.freezer_enabled():
            return
        self.freezer_original = self.adb("shell", "settings", "get", "global", "cached_apps_freezer")
        self.adb("shell", "settings", "put", "global", "cached_apps_freezer", "disabled")
        self.await_freezer(False)

    def await_freezer(self, enabled: bool) -> None:
        deadline = time.monotonic() + 5
        while self.freezer_enabled() != enabled:
            if time.monotonic() >= deadline:
                self.reboot()
                if self.freezer_enabled() != enabled:
                    raise RuntimeError("Emulator did not apply the cached-app freezer setting")
                return
            time.sleep(0.25)

    def restore_freezer(self) -> None:
        if self.freezer_original is None:
            return
        if self.freezer_original in {"null", ""}:
            self.adb("shell", "settings", "delete", "global", "cached_apps_freezer")
        else:
            self.adb("shell", "settings", "put", "global", "cached_apps_freezer", self.freezer_original)
        self.await_freezer(True)
        self.freezer_original = None
