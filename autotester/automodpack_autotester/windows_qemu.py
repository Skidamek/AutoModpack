"""QEMU/KVM command construction, swtpm startup, and golden-image snapshot inspection."""
from __future__ import annotations

import json
import socket
import subprocess
import time
from dataclasses import dataclass
from pathlib import Path


@dataclass(frozen=True)
class WindowsVmConfig:
    vm_dir: Path
    golden_disk: Path
    memory: str
    cpus: int
    machine: str
    disk_interface: str
    nic: str
    tpm: bool
    guest_agent_port: int
    warm: bool = True
    max_vms: int = 2

    @classmethod
    def from_settings(cls, settings: dict) -> "WindowsVmConfig":
        cfg = settings.get("windowsVm") or {}
        vm_dir = Path(str(cfg.get("dir", "~/.cache/automodpack-autotest/windows-vm"))).expanduser().resolve()
        return cls(
            vm_dir=vm_dir,
            golden_disk=vm_dir / "windows-golden.qcow2",
            memory=str(cfg.get("memory", "6G")),
            cpus=int(cfg.get("cpus", 6)),
            machine=str(cfg.get("machine", "pc")),
            disk_interface=str(cfg.get("diskInterface", "ide")),
            nic=str(cfg.get("nic", "e1000e")),
            tpm=bool(cfg.get("tpm", True)),
            guest_agent_port=int(cfg.get("agentPort", 19450)),
            warm=bool(cfg.get("warmSnapshot", True)),
            max_vms=int(cfg.get("maxVms", 2)),
        )


def build_qemu_argv(
    cfg: WindowsVmConfig,
    *,
    host_agent_port: int,
    qmp_socket: Path,
    tpm_socket: Path | None = None,
    ssh_host_port: int | None = None,
    ephemeral: bool = True,
    iso: Path | None = None,
    virtio_iso: Path | None = None,
    display: str = "none",
    incoming: str | None = None,
) -> list[str]:
    """Construct the QEMU/KVM command line for booting or restoring the Windows worker."""
    hostfwds = [f"hostfwd=tcp:127.0.0.1:{host_agent_port}-:{cfg.guest_agent_port}"]
    if ssh_host_port:
        hostfwds.append(f"hostfwd=tcp:127.0.0.1:{ssh_host_port}-:22")
    drive_spec = f"file={cfg.golden_disk},format=qcow2,if={cfg.disk_interface},cache=writeback"
    if cfg.disk_interface == "ide":
        drive_spec += ",index=0"
    argv = [
        "qemu-system-x86_64",
        "-enable-kvm",
        "-machine",
        f"{cfg.machine},accel=kvm",
        "-cpu",
        "host",
        "-smp",
        str(cfg.cpus),
        "-m",
        cfg.memory,
        "-drive",
        drive_spec,
        "-netdev",
        "user,id=net0," + ",".join(hostfwds),
        "-device",
        f"{cfg.nic},netdev=net0",
        "-qmp",
        f"unix:{qmp_socket},server=on,wait=off",
        "-display",
        display,
    ]
    if tpm_socket is not None:
        argv.extend(
            [
                "-chardev",
                f"socket,id=chrtpm,path={tpm_socket}",
                "-tpmdev",
                "emulator,id=tpm0,chardev=chrtpm",
                "-device",
                "tpm-tis,tpmdev=tpm0",
            ]
        )
    if ephemeral:
        argv.append("-snapshot")
    if incoming is not None:
        argv.extend(["-incoming", incoming])
    if iso is not None:
        argv.extend(["-cdrom", str(iso)])
    if virtio_iso is not None:
        argv.extend(["-drive", f"file={virtio_iso},media=cdrom"])
    return argv


def start_swtpm(tpm_dir: Path) -> tuple[subprocess.Popen, Path]:
    tpm_dir.mkdir(parents=True, exist_ok=True)
    sock = tpm_dir / "swtpm.sock"
    sock.unlink(missing_ok=True)
    proc = subprocess.Popen(
        [
            "swtpm",
            "socket",
            "--tpm2",
            "--tpmstate",
            f"dir={tpm_dir}",
            "--ctrl",
            f"type=unixio,path={sock}",
            "--log",
            f"file={tpm_dir / 'swtpm.log'}",
        ],
        stdout=subprocess.DEVNULL,
        stderr=subprocess.DEVNULL,
    )
    deadline = time.monotonic() + 10.0
    while time.monotonic() < deadline:
        if sock.exists():
            return proc, sock
        time.sleep(0.05)
    proc.terminate()
    raise RuntimeError(f"swtpm did not create socket at {sock}")


class QmpClient:
    """A minimal QMP connection: one command at a time, events skipped."""

    def __init__(self, path: Path, timeout: float = 10.0):
        deadline = time.monotonic() + timeout
        while True:
            try:
                self._sock = socket.socket(socket.AF_UNIX)
                self._sock.connect(str(path))
                break
            except OSError:
                self._sock.close()
                if time.monotonic() > deadline:
                    raise
                time.sleep(0.05)
        self._file = self._sock.makefile("rw", encoding="utf-8")
        self._file.readline()
        self.command("qmp_capabilities")

    def command(self, name: str, **arguments) -> dict:
        self._file.write(json.dumps({"execute": name, "arguments": arguments}) + "\n")
        self._file.flush()
        while True:
            line = self._file.readline()
            if not line:
                raise ConnectionError(f"QMP closed during {name!r}")
            message = json.loads(line)
            if "error" in message:
                raise RuntimeError(f"QMP {name!r} failed: {message['error']}")
            if "return" in message:
                return message["return"]

    def wait_migration(self, timeout: float) -> str:
        """Polls until a save or load finishes and returns its final status."""
        deadline = time.monotonic() + timeout
        while time.monotonic() < deadline:
            status = str(self.command("query-migrate").get("status"))
            if status in ("completed", "failed", "cancelled"):
                return status
            time.sleep(0.1)
        return "timed out"

    def close(self) -> None:
        self._file.close()
        self._sock.close()
