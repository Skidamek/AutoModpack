"""A warm RAM snapshot of the Windows worker: booted once, saved paused, restored per case.

Receipts (2026-12-17, 6G guest, gate on 26.3-neoforge): a cold boot took 26-69s to the agent ping and the gate 232s;
a restore takes 5-7s to the ping and the gate 152s. The snapshot costs 1.2 GiB (overlay plus zstd RAM state) and
about 80s to build. Pre-reading the game files into the guest's memory before saving tripled that size and took 8
minutes per build without making launches reliably faster.
"""
from __future__ import annotations

import dataclasses
import fcntl
import json
import os
import shutil
import subprocess
import tempfile
import time
from pathlib import Path

from .process import PortReservation
from .windows_agent_client import wait_for_agent
from .windows_qemu import WindowsVmConfig, QmpClient, build_qemu_argv, start_swtpm

FORMAT = 2
# Lets post-boot background work (services, defender, indexing) go quiet before the RAM is saved.
SETTLE_SECONDS = 20.0


class WarmSnapshot:
    def __init__(self, cfg: WindowsVmConfig):
        self.cfg = cfg
        self.disk = cfg.vm_dir / "warm.qcow2"
        self.state = cfg.vm_dir / "warm.state.zst"
        self.meta = cfg.vm_dir / "warm.json"

    def incoming_uri(self) -> str:
        return f"exec:zstd -dc {self.state}"

    def _fingerprint(self) -> dict:
        golden = self.cfg.golden_disk.stat()
        qemu = subprocess.run(["qemu-system-x86_64", "--version"], capture_output=True, text=True, check=False).stdout
        return {
            "format": FORMAT,
            "golden": [golden.st_size, golden.st_mtime_ns],
            "qemu": qemu.splitlines()[0] if qemu else "",
            "vm": [self.cfg.memory, self.cfg.cpus, self.cfg.machine, self.cfg.disk_interface, self.cfg.nic, self.cfg.tpm],
        }

    def current(self) -> bool:
        """Whether a snapshot matching this golden image, QEMU and VM shape is saved."""
        return self.cfg.golden_disk.is_file() and self._valid(self._fingerprint())

    def _valid(self, fingerprint: dict) -> bool:
        if not (self.disk.is_file() and self.state.is_file() and self.meta.is_file()):
            return False
        try:
            return json.loads(self.meta.read_text(encoding="utf-8")) == fingerprint
        except (OSError, ValueError):
            return False

    def ensure(self) -> None:
        """Builds the snapshot unless a matching one exists; one builder at a time across processes."""
        self.cfg.vm_dir.mkdir(parents=True, exist_ok=True)
        with (self.cfg.vm_dir / "warm.lock").open("w") as lock:
            fcntl.flock(lock, fcntl.LOCK_EX)
            fingerprint = self._fingerprint()
            if self._valid(fingerprint):
                return
            self._build(fingerprint)

    def _build(self, fingerprint: dict) -> None:
        for path in (self.meta, self.state, self.disk):
            path.unlink(missing_ok=True)
        print(f"[windows-vm] building the warm snapshot in {self.cfg.vm_dir} (one-time, a few minutes)", flush=True)
        subprocess.run(
            ["qemu-img", "create", "-q", "-f", "qcow2", "-b", str(self.cfg.golden_disk), "-F", "qcow2", str(self.disk)],
            check=True,
        )
        tmp = Path(tempfile.mkdtemp(prefix="amp-winvm-warm-"))
        vm = tpm = None
        try:
            tpm_sock = None
            if self.cfg.tpm:
                tpm_dir = tmp / "tpm"
                if (self.cfg.vm_dir / "tpm").is_dir():
                    shutil.copytree(self.cfg.vm_dir / "tpm", tpm_dir, ignore=shutil.ignore_patterns("*.sock"))
                tpm, tpm_sock = start_swtpm(tpm_dir)
            ports = PortReservation(1)
            port = ports.ports[0]
            ports.release()
            argv = build_qemu_argv(
                dataclasses.replace(self.cfg, golden_disk=self.disk), host_agent_port=port,
                qmp_socket=tmp / "qmp.sock", tpm_socket=tpm_sock, ephemeral=False)
            vm = subprocess.Popen(argv, stdout=(tmp / "qemu.log").open("wb"), stderr=subprocess.STDOUT)
            wait_for_agent(port, vm, 180.0, tmp / "qemu.log")
            time.sleep(SETTLE_SECONDS)
            qmp = QmpClient(tmp / "qmp.sock")
            qmp.command("stop")
            partial = self.state.with_suffix(".partial")
            qmp.command("migrate", uri=f"exec:zstd -T0 -3 -q -f -o {partial}")
            status = qmp.wait_migration(600.0)
            if status != "completed":
                raise RuntimeError(f"saving the warm Windows snapshot ended {status!r}")
            qmp.command("quit")
            vm.wait(timeout=60)
            os.replace(partial, self.state)
            tmp_meta = self.meta.with_suffix(".tmp")
            tmp_meta.write_text(json.dumps(fingerprint), encoding="utf-8")
            os.replace(tmp_meta, self.meta)
        except BaseException:
            for path in (self.meta, self.state, self.state.with_suffix(".partial"), self.disk):
                path.unlink(missing_ok=True)
            raise
        finally:
            for proc in (vm, tpm):
                if proc is not None and proc.poll() is None:
                    proc.kill()
                    proc.wait(timeout=10)
            shutil.rmtree(tmp, ignore_errors=True)
        size = (self.disk.stat().st_blocks + self.state.stat().st_blocks) * 512
        print(f"[windows-vm] warm snapshot ready ({size / 2**30:.1f} GiB on disk)", flush=True)
