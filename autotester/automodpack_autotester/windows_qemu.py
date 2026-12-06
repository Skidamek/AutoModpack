"""QEMU/KVM command construction, swtpm startup, and golden-image snapshot inspection."""
from __future__ import annotations

import shutil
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
    snapshot_name: str
    guest_agent_port: int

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
            snapshot_name=str(cfg.get("snapshotName", "ready")),
            guest_agent_port=int(cfg.get("agentPort", 19450)),
        )


def build_qemu_argv(
    cfg: WindowsVmConfig,
    *,
    host_agent_port: int,
    qmp_socket: Path,
    tpm_socket: Path | None = None,
    ssh_host_port: int | None = None,
    load_snapshot: bool = True,
    ephemeral: bool = True,
    iso: Path | None = None,
    virtio_iso: Path | None = None,
    display: str = "none",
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
    elif load_snapshot and cfg.snapshot_name:
        argv.extend(["-loadvm", cfg.snapshot_name])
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


def disk_has_snapshot(disk: Path, name: str) -> bool:
    if not name or not shutil.which("qemu-img"):
        return False
    res = subprocess.run(["qemu-img", "snapshot", "-l", str(disk)], capture_output=True, text=True, check=False)
    return any(len(line.split()) >= 2 and line.split()[1] == name for line in res.stdout.splitlines())
