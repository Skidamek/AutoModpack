"""One ephemeral Windows KVM worker per case, or reuse of a live guest agent."""
from __future__ import annotations

import dataclasses
import os
import shutil
import subprocess
import tempfile
import threading
import time
from pathlib import Path

from .process import PortReservation
from .windows_agent_client import AgentRpcClient, run_powershell, wait_for_agent
from .windows_qemu import QmpClient, WindowsVmConfig, build_qemu_argv, start_swtpm
from .windows_warm import WarmSnapshot

# Each guest takes its full configured RAM (6G by default); a host with ~18G free fits two next to the Linux servers.
_VM_SLOTS: dict[int, threading.BoundedSemaphore] = {}
_VM_SLOTS_LOCK = threading.Lock()


def _vm_slots(limit: int) -> threading.BoundedSemaphore:
    with _VM_SLOTS_LOCK:
        return _VM_SLOTS.setdefault(limit, threading.BoundedSemaphore(max(1, limit)))


class SharedVmSession:
    """Owns one ephemeral Windows KVM worker (restored from the warm snapshot, else cold-booted), or reuses a live agent."""

    def __init__(self, cfg: WindowsVmConfig):
        self.cfg = cfg
        self._lock = threading.Lock()
        self._agent: AgentRpcClient | None = None
        self._failed: Exception | None = None
        self._vm_proc: subprocess.Popen | None = None
        self._tpm_proc: subprocess.Popen | None = None
        self._tmp_dir: Path | None = None
        self._slot: threading.BoundedSemaphore | None = None
        self._prepared_targets: set[str] = set()
        self._prepared_lock = threading.Lock()

    def is_connected(self) -> bool:
        return self._agent is not None

    def target_prepared(self, target_id: str) -> bool:
        """Whether this VM session already installed the target's profile; a fresh session starts empty."""
        with self._prepared_lock:
            return target_id in self._prepared_targets

    def mark_target_prepared(self, target_id: str) -> None:
        with self._prepared_lock:
            self._prepared_targets.add(target_id)

    def agent(self) -> AgentRpcClient:
        with self._lock:
            if self._agent is not None:
                return self._agent
            if self._failed is not None:
                raise self._failed
            env_agent = os.environ.get("AUTOMODPACK_WINDOWS_AGENT", f"127.0.0.1:{self.cfg.guest_agent_port}")
            host, port_str = env_agent.rsplit(":", 1)
            try:
                probe = AgentRpcClient(host, int(port_str), timeout=2.0)
                probe.call("ping")
                self._agent = AgentRpcClient(host, int(port_str), timeout=30.0)
                return self._agent
            except Exception:
                pass
            if not self.cfg.golden_disk.is_file():
                err = RuntimeError(
                    f"No running Windows agent at {env_agent} and golden image not found at {self.cfg.golden_disk}. "
                    "Run `autotester windows-vm init --from-disk <win.qcow2>` and `autotester windows-vm snapshot` first."
                )
                self._failed = err
                raise err
            try:
                self._agent = self._launch_locked()
                return self._agent
            except Exception as err:
                self._close_locked()
                self._failed = err
                raise

    def _launch_locked(self) -> AgentRpcClient:
        warm = WarmSnapshot(self.cfg) if self.cfg.warm else None
        if warm is not None:
            warm.ensure()
        self._slot = _vm_slots(self.cfg.max_vms)
        self._slot.acquire()
        tmp_dir = Path(tempfile.mkdtemp(prefix="amp-winvm-"))
        self._tmp_dir = tmp_dir
        tpm_sock: Path | None = None
        if self.cfg.tpm:
            tpm_copy = tmp_dir / "tpm"
            golden_tpm = self.cfg.vm_dir / "tpm"
            if golden_tpm.is_dir():
                shutil.copytree(golden_tpm, tpm_copy, ignore=shutil.ignore_patterns("*.sock"))
            self._tpm_proc, tpm_sock = start_swtpm(tpm_copy)
        ports = PortReservation(1)
        host_port = ports.ports[0]
        ports.release()
        qmp = tmp_dir / "qmp.sock"
        log = tmp_dir / "qemu.log"
        # -snapshot keeps every write in a throwaway overlay, so neither the golden image nor the warm one changes.
        cfg = self.cfg if warm is None else dataclasses.replace(self.cfg, golden_disk=warm.disk)
        argv = build_qemu_argv(
            cfg, host_agent_port=host_port, qmp_socket=qmp, tpm_socket=tpm_sock, ephemeral=True,
            incoming=None if warm is None else warm.incoming_uri())
        with log.open("wb") as out:
            self._vm_proc = subprocess.Popen(argv, stdout=out, stderr=subprocess.STDOUT)
        if warm is None:
            return wait_for_agent(host_port, self._vm_proc, 180.0, log)
        monitor = QmpClient(qmp)
        try:
            status = monitor.wait_migration(120.0)
            if status != "completed":
                raise RuntimeError(f"restoring the warm Windows snapshot ended {status!r}\n{log.read_text(errors='replace')}")
            # The snapshot was saved paused, so the guest resumes only when told to.
            monitor.command("cont")
        finally:
            monitor.close()
        agent = wait_for_agent(host_port, self._vm_proc, 60.0, log)
        _sync_guest_clock(agent)
        return agent

    def close(self) -> None:
        with self._lock:
            self._close_locked()

    def _close_locked(self) -> None:
        if self._vm_proc is not None:
            self._vm_proc.terminate()
            try:
                self._vm_proc.wait(timeout=10)
            except subprocess.TimeoutExpired:
                self._vm_proc.kill()
            self._vm_proc = None
        if self._tpm_proc is not None:
            self._tpm_proc.terminate()
            try:
                self._tpm_proc.wait(timeout=5)
            except subprocess.TimeoutExpired:
                self._tpm_proc.kill()
            self._tpm_proc = None
        if self._tmp_dir is not None:
            shutil.rmtree(self._tmp_dir, ignore_errors=True)
            self._tmp_dir = None
        if self._slot is not None:
            self._slot.release()
            self._slot = None
        self._agent = None


def _sync_guest_clock(agent: AgentRpcClient) -> None:
    """A restored guest wakes with the clock of the moment it was saved; certificates and file times need the real one."""
    millis = int(time.time() * 1000)
    run_powershell(
        agent, "clock-sync",
        f"Set-Date -Date ([DateTimeOffset]::FromUnixTimeMilliseconds({millis}).LocalDateTime) | Out-Null", 30.0)
