"""One ephemeral Windows KVM worker per autotester run, or reuse of a live guest agent."""
from __future__ import annotations

import os
import shutil
import subprocess
import tempfile
import threading
import time
from pathlib import Path

from .process import PortReservation
from .windows_agent_client import AgentRpcClient
from .windows_qemu import WindowsVmConfig, build_qemu_argv, start_swtpm


class SharedVmSession:
    """Owns one ephemeral -snapshot -loadvm Windows KVM worker per autotester run (or reuses a live agent)."""

    def __init__(self, cfg: WindowsVmConfig):
        self.cfg = cfg
        self._lock = threading.Lock()
        self._agent: AgentRpcClient | None = None
        self._failed: Exception | None = None
        self._vm_proc: subprocess.Popen | None = None
        self._tpm_proc: subprocess.Popen | None = None
        self._tmp_dir: Path | None = None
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
            # QEMU forbids combining -snapshot (anonymous overlay) with -loadvm (internal snapshot on the backing image);
            # an ephemeral -snapshot boot starts Windows + AutoModpackWindowsAgent cleanly in ~25s without mutating golden_disk.
            argv = build_qemu_argv(
                self.cfg,
                host_agent_port=host_port,
                qmp_socket=qmp,
                tpm_socket=tpm_sock,
                load_snapshot=False,
                ephemeral=True,
            )
            log = (tmp_dir / "qemu.log").open("wb")
            self._vm_proc = subprocess.Popen(argv, stdout=log, stderr=subprocess.STDOUT)
            probe_agent = AgentRpcClient("127.0.0.1", host_port, timeout=3.0)
            deadline = time.monotonic() + 180.0
            while time.monotonic() < deadline:
                if self._vm_proc.poll() is not None:
                    err = RuntimeError(f"QEMU exited early (code={self._vm_proc.returncode})\n{(tmp_dir / 'qemu.log').read_text(errors='replace')}")
                    self._failed = err
                    self._close_locked()
                    raise err
                try:
                    probe_agent.call("ping")
                    self._agent = AgentRpcClient("127.0.0.1", host_port, timeout=30.0)
                    return self._agent
                except Exception:
                    time.sleep(0.25)
            self._close_locked()
            err = TimeoutError("Windows KVM worker agent did not respond after boot/snapshot restore")
            self._failed = err
            raise err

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
        self._agent = None
