"""Windows VM provider: native Linux server plus real Windows clients inside one shared KVM guest."""
from __future__ import annotations

import os
import shutil
import threading
from pathlib import Path

from .config import Target
from .local import LocalServer
from .provider import Capabilities, ServerProcess
from .windows_client import WindowsVmClient
from .windows_qemu import WindowsVmConfig, disk_has_snapshot
from .windows_session import SharedVmSession


class WindowsVmProvider:
    """Runs the Minecraft server natively on Linux and the client inside a shared ephemeral KVM Windows VM."""

    def __init__(self, settings: dict):
        self.vm_cfg = WindowsVmConfig.from_settings(settings)
        self._lock = threading.Lock()
        self._running_cases = 0
        self._session = SharedVmSession(self.vm_cfg)
        self.capabilities = Capabilities(name="windows-vm", os_family="windows", native_windows_ntfs=True, rendered_ui=False)

    def case_started(self) -> None:
        with self._lock:
            self._running_cases += 1

    def case_finished(self) -> None:
        with self._lock:
            self._running_cases -= 1
            if self._running_cases == 0:
                self._recycle_locked()

    def _recycle_locked(self) -> None:
        self._session.close()
        self._session = SharedVmSession(self.vm_cfg)

    def prerequisites(self, settings: dict, targets: list[Target]) -> list[tuple[str, bool, str]]:
        kvm_ok = os.access("/dev/kvm", os.R_OK | os.W_OK)
        qemu = shutil.which("qemu-system-x86_64")
        disk_ok = self.vm_cfg.golden_disk.is_file()
        snap_ok = disk_ok and disk_has_snapshot(self.vm_cfg.golden_disk, self.vm_cfg.snapshot_name)
        checks = [
            ("kvm", kvm_ok, "/dev/kvm readable & writable" if kvm_ok else "/dev/kvm not accessible"),
            ("qemu", bool(qemu), qemu or "qemu-system-x86_64 not on PATH"),
            ("windowsGoldenImage", disk_ok, str(self.vm_cfg.golden_disk) if disk_ok else f"missing ({self.vm_cfg.golden_disk})"),
            ("windowsSnapshot", snap_ok, f"{self.vm_cfg.snapshot_name!r} present" if snap_ok else f"{self.vm_cfg.snapshot_name!r} not saved yet (run `autotester windows-vm snapshot`)"),
        ]
        if self.vm_cfg.tpm:
            swtpm = shutil.which("swtpm")
            checks.append(("swtpm", bool(swtpm), swtpm or "swtpm not on PATH"))
        return checks

    def create_server(self, target: Target, settings: dict, server_dir: Path, artifact: Path) -> ServerProcess:
        return LocalServer(target, settings, server_dir, artifact, bind_ip="0.0.0.0", advertise_host="10.0.2.2")

    def create_client(self, name: str, target: Target, settings: dict, client_root: Path, artifact: Path) -> WindowsVmClient:
        with self._lock:
            session = self._session
        return WindowsVmClient(name, target, settings, client_root, artifact, session)

    def close(self) -> None:
        with self._lock:
            self._session.close()
