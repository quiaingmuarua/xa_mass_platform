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
        self.adb("reboot")
        # The old transport can still report boot_completed=1 immediately after
        # reboot returns. Fence that transport before accepting the next boot.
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
        self.freezer_original = (
            self.adb("shell", "device_config", "get", "activity_manager_native_boot", "use_freezer"),
            self.adb("shell", "settings", "get", "global", "cached_apps_freezer"),
        )
        self.adb("shell", "device_config", "put", "activity_manager_native_boot", "use_freezer", "false")
        self.adb("shell", "settings", "put", "global", "cached_apps_freezer", "disabled")
        self.reboot()
        if self.freezer_enabled():
            raise RuntimeError("Emulator cached-app freezer remained enabled")

    def restore_freezer(self) -> None:
        if self.freezer_original is None:
            return
        native, global_value = self.freezer_original
        for prefix, key, value in [
            (["shell", "device_config", "activity_manager_native_boot"], "use_freezer", native),
            (["shell", "settings", "global"], "cached_apps_freezer", global_value),
        ]:
            verb = "delete" if value in {"null", ""} else "put"
            command = [*prefix[:2], verb, *prefix[2:], key]
            if verb == "put":
                command.append(value)
            self.adb(*command)
        self.reboot()
        self.freezer_original = None
